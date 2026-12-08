package com.clipbridge.app.service

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import com.clipbridge.app.data.ClipOrigin
import com.clipbridge.app.data.HashCache
import com.clipbridge.app.data.Hashing
import com.clipbridge.app.data.ImageFingerprint
import com.clipbridge.app.data.StatusHolder

/**
 * 截图上行：监听相册里**新产生**的截图，上传后作为 image 内容同步出去。
 *
 * ## 为什么不能像 Windows 端那样监控目录
 *
 * Android 10 起的分区存储下，直接遍历 `/sdcard` 已经读不到别的应用写入的文件，
 * MediaStore 是唯一受支持的入口。好处是除媒体读取权限外不需要任何额外权限。
 *
 * ## 关于权限
 *
 * Android 13+ 需要 `READ_MEDIA_IMAGES`，更早需要 `READ_EXTERNAL_STORAGE`。
 * 这是个"读你所有照片"级别的权限，所以默认关闭、由用户在 App 里显式开启。
 * 没有权限时不注册监听，并在诊断里写明 —— 否则表现只是"开了却不生效"。
 *
 * ## 只同步"当前这一次"
 *
 * 记录 `start()` 的时刻，比它更早的文件一律忽略。用户在开启这个功能之前
 * 拍过的截图不会被补发 —— 与"只同步当前这一次操作"的整体约定一致。
 */
class ScreenshotWatcher(private val ctx: Context) {

    companion object {
        private const val TAG = "ClipBridgeShot"

        /**
         * 截图在文件名或所在目录里会出现的字样。
         * 厂商差异极大（Screenshot_2026…、截屏_…、Screenshots/…），逐一列举。
         */
        private val KEYWORDS = listOf(
            "screenshot", "screen_shot", "screen-shot",
            "截屏", "截图", "屏幕截图",
        )

        /** 已处理 MediaStore 条目最多记多少条（防长期运行内存无上限增长） */
        private const val MAX_HANDLED = 500

        /** 需要申请的权限名。Android 13 起按媒体类型细分。 */
        fun requiredPermission(): String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }

        fun hasPermission(ctx: Context): Boolean =
            ContextCompat.checkSelfPermission(ctx, requiredPermission()) ==
                PackageManager.PERMISSION_GRANTED
    }

    private var thread: HandlerThread? = null
    private var observer: ContentObserver? = null
    private var handler: Handler? = null
    private var startedAtMs = 0L

    /** 正在处理中的 URI：提交通知与超时重试可能并发到达，处理中的跳过 */
    private val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 每个 URI 的重试计数（等待超时后的退避重试，不是无上限） */
    private val retryAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** 未就绪重试上限：1s→2s→4s→8s→16s→30s→30s→30s，约 2 分钟总窗口 */
    private val MAX_READ_RETRIES = 8

    /**
     * 已经处理过的 MediaStore 条目。
     *
     * 系统对一次截图会触发**多次** onChange（插入、IS_PENDING 置 0 各一次），
     * 而 handle() 每次都重新读文件 —— 如果某次读到的还是没写完的半截数据，
     * 内容哈希就和完整版不同，HashCache 那道去重挡不住，结果同一张截图被上行两次。
     * 所以这里按条目直接去重。
     *
     * ⚠️ 必须加锁：handle() 跑在 HandlerThread 上，而 stop() 由主线程调用并清理它。
     * 早先注释写的"都在同一 HandlerThread 上跑，不用加锁"是错的。
     *
     * ⚠️ 必须有上限：进程长期存活时只增不减，截图刷得多了会一直吃内存。
     * 用一个简单的环形淘汰（保留最近 MAX_HANDLED 条）即可 —— 更早的条目
     * 系统也不会再对它触发 onChange 了。
     */
    private val handledUris = object : LinkedHashSet<String>() {
        // 继承 LinkedHashSet 以保留插入顺序，供淘汰最旧的一项
    }
    private val handledLock = Any()

    private fun markHandled(uri: String): Boolean = synchronized(handledLock) {
        retryAttempts.remove(uri)
        if (!handledUris.add(uri)) return false
        while (handledUris.size > MAX_HANDLED) {
            val oldest = handledUris.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            }
        }
        true
    }

    /**
     * 截图未就绪时的退避重试：1s→2s→4s→8s→16s→30s…封顶 30s，共
     * [MAX_READ_RETRIES] 轮（约 2 分钟窗口）。期间系统的提交通知
     * 也会触发 handle()（同 URI 并发由 inFlight 去重），两条路谁先
     * 就绪谁先上传。重试耗尽才标记终态。
     */
    private fun scheduleRetry(uri: Uri, key: String) {
        val h = handler ?: return
        val n = retryAttempts.merge(key, 1, Int::plus) ?: 1
        if (n > MAX_READ_RETRIES) {
            StatusHolder.addDiag("截图多次重试仍不可读，放弃：$key")
            markHandled(key)
            return
        }
        val delayMs = (1000L shl (n - 1).coerceAtMost(5)).coerceAtMost(30_000L)
        Log.i(TAG, "截图未就绪，${delayMs / 1000}s 后重试（第 $n 次）")
        h.postDelayed({ handle(uri) }, delayMs)
    }

    private fun clearHandled() = synchronized(handledLock) {
        handledUris.clear()
    }

    fun isRunning(): Boolean = observer != null

    /** 注册监听。没权限时直接返回 false，由调用方提示用户。 */
    fun start(): Boolean {
        if (observer != null) return true
        if (!hasPermission(ctx)) {
            StatusHolder.addDiag("截图监听未启动：缺少${requiredPermission().substringAfterLast('.')} 权限")
            return false
        }

        val t = HandlerThread("ClipBridge.Shots").also { it.start() }
        thread = t
        startedAtMs = System.currentTimeMillis()

        val h = Handler(t.looper)
        handler = h
        val obs = object : ContentObserver(h) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val target = uri ?: return
                // 立即响应：等待逻辑全部交给 handle 里的 pending 轮询
                //（100ms 步进），不设固定延迟 —— 那是旧版最大的延迟来源。
                h.post { handle(target) }
            }
        }
        ctx.contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs
        )
        observer = obs

        // 主通道已切换为 LSPosed SystemUI 钩子（文件保存完成即推 URI，
        // 与截图目录无关）；本 MediaStore 监听保留作兜底（无 LSPosed 或
        // 钩点失效时仍能上行）。

        StatusHolder.addDiag("✅ 截图监听已启动（只同步此后新拍的截图）")
        return true
    }

    fun stop() {
        observer?.let { runCatching { ctx.contentResolver.unregisterContentObserver(it) } }
        observer = null
        clearHandled()
        thread?.quitSafely()
        thread = null
        StatusHolder.addDiag("截图监听已停止")
    }

    // ---------- 单个新图片 ----------

    /**
     * 等 IS_PENDING 清零后**一次读入**。
     *
     * 旧实现的两个延迟来源都已消除：
     *   1. onChange 后固定等 800ms —— 已删，事件到达即刻开始处理；
     *   2. 反复全量读文件比对大小 —— 每轮几百毫秒，累计可达 6 秒。
     *
     * 现在的等待逻辑只查元数据（IS_PENDING 列），不读文件：
     * MediaProvider 在 commit（pending→0）时保证文件已完整落盘，
     * 所以 pending 清零后读到的必然是完整内容，无需再比对大小。
     * 轮询步进 100ms，总预算 3s（覆盖 SystemUI 写大图的窗口）。
     *
     * 跑在 HandlerThread 上，sleep 不卡 UI。
     */
    private fun readStableBytes(uri: Uri, name: String): ByteArray? {
        val start = SystemClock.elapsedRealtime()
        // 预算 30s（120 轮 × 250ms）：实测部分 ROM 的截图行会保持 pending
        // 较久，3s 不够。等待期间只查元数据不读文件。
        repeat(120) {
            if (!isPending(uri)) {
                val bytes = try {
                    ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } catch (e: SecurityException) {
                    // pending 清零与可见性之间存在竞态，当轮未就绪
                    null
                }
                if (bytes != null && bytes.isNotEmpty()) {
                    Log.i(TAG, "截图就绪耗时 ${SystemClock.elapsedRealtime() - start}ms（${bytes.size / 1024}KB）")
                    return bytes
                }
            }
            Thread.sleep(250)
        }
        StatusHolder.addDiag("截图等待超时（30s），转入重试：$name")
        return null
    }

    /**
     * 该 MediaStore 条目是否仍处于 IS_PENDING。
     *
     * 行查不到（非 owner 时 pending 行可能被过滤）或查询失败时按"仍在
     * pending"处理，交给外层继续等 —— 误判成"非 pending"才会真的出错。
     */
    private fun isPending(uri: Uri): Boolean = runCatching {
        ctx.contentResolver.query(
            uri, arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null
        )?.use { c -> c.moveToFirst() && (c.getInt(0) ?: 0) == 1 }
    }.getOrNull() ?: true

    private fun handle(uri: Uri) {
        val key = uri.toString()
        // 同一 URI 并发去重：提交通知与超时重试可能撞车，在处理中的直接跳过
        if (!inFlight.add(key)) return
        try {
            val info = queryInfo(uri)
            if (info == null) {
                // pending 行对非 owner 可能不可见 —— 还没就绪，不是终态
                scheduleRetry(uri, key)
                return
            }
            if (!info.looksLikeScreenshot) {
                markHandled(key) // 终态：与本应用无关的图片
                return
            }
            // 只认比监听启动更晚的文件，避免把相册里的历史截图补发出去
            if (info.addedAtMs < startedAtMs) {
                markHandled(key) // 终态：历史内容
                return
            }

            val bytes = readStableBytes(uri, info.name)
            if (bytes == null || bytes.isEmpty()) {
                // 超时放弃 —— 刻意不 markHandled：等待系统提交通知
                //（或下轮重试）再次进入，直到就绪或重试次数耗尽
                scheduleRetry(uri, key)
                return
            }

            val done = ScreenshotRelay.process(info.name, bytes, ClipOrigin.SCREENSHOT)
            if (done) {
                markHandled(key) // 上行成功（或确认无需上行）才是终态
            } else {
                // 未连接/上传失败：可重试失败 —— 不终态化，退避重试，
                // 重连后自动补上（不漏图的关键）
                scheduleRetry(uri, key)
            }
        } catch (e: Exception) {
            StatusHolder.addDiag("截图处理异常：${e.message}")
            Log.w(TAG, "处理截图失败", e)
            scheduleRetry(uri, key)
        } finally {
            inFlight.remove(key)
        }
    }

    private data class Info(
        val name: String,
        val hint: String,
        val mime: String,
        val addedAtMs: Long,
    ) {
        /** 文件名或所在目录里出现截图关键字即认为是截图 */
        val looksLikeScreenshot: Boolean
            get() {
                // 自己下行接收目录（Pictures/ClipBridge）里的图，绝不能当"新截图"再上行 ——
                // 否则"收到图 → 存相册 → 又被截图监听发回去"会形成回环，
                // 三端各多出一份内容相同、大小不同的图。
                if (hint.lowercase().contains("clipbridge")) return false
                val hay = (name + " " + hint).lowercase()
                return KEYWORDS.any { hay.contains(it) }
            }
    }

    private fun queryInfo(uri: Uri): Info? {
        // RELATIVE_PATH 是 API 29+ 的字段；更早的版本只有已废弃的 DATA
        val pathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.RELATIVE_PATH
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Images.Media.DATA
        }
        val projection = arrayOf(
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.MIME_TYPE,
            pathCol,
        )

        ctx.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return null
            val name = c.getString(0) ?: return null
            val addedAtMs = (c.getLong(1) ?: 0L) * 1000L
            val mime = c.getString(2) ?: ""
            val hint = c.getString(3) ?: ""
            return Info(name = name, hint = hint, mime = mime, addedAtMs = addedAtMs)
        }
        return null
    }

    /** 便于将来需要按 id 取 URI（当前用不到，保留给"截图去重"之类扩展） */
    @Suppress("unused")
    private fun uriOf(id: Long): Uri =
        ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
}
