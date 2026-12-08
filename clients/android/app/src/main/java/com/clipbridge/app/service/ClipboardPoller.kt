package com.clipbridge.app.service

import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import com.clipbridge.app.data.ClipOrigin
import com.clipbridge.app.data.HashCache
import com.clipbridge.app.data.Hashing
import com.clipbridge.app.data.StatusHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 剪贴板直读轮询 —— LSPosed 路径的上行实现，**不依赖无障碍服务**。
 *
 * ## 为什么需要它
 *
 * 原有的上行触发依赖无障碍服务的 `OnPrimaryClipChangedListener`，而无障碍服务
 * 依赖系统绑定（Binding services），在部分 ROM 上会静默失效（App 更新后不重绑、
 * 被安全软件冻结、ColorOS 省电策略等）。LSPosed 模块在 system_server 里按包名
 * 放行本应用后，本应用在后台**读剪贴板是允许的** —— 于是"轮询"从不可行变成
 * 最简单可靠的方案：每 2.5s 读一次，读到新内容就上行。
 *
 * ## 与其他路径的关系
 *
 *   · 无障碍监听器活着时：它先触发（即时），轮询随后读到同一内容，
 *     哈希已在缓存里 → 跳过。两条路径互不冲突。
 *   · 无障碍监听器死了：轮询是唯一上行触发，最坏延迟 = 轮询间隔。
 *   · 下行写入：SyncEngine.onText 先登记哈希再写剪贴板，轮询读到后命中缓存跳过，
 *     不会形成回环。
 *
 * ## 语义
 *
 * 与无障碍服务一致：启动瞬间剪贴板里已有的内容登记为历史，不补发 ——
 * "同步只针对当前这一次复制"。
 */
object ClipboardPoller {

    private const val TAG = "ClipBridgePoll"

    /** 轮询间隔。2.5s 在"及时性"与"无钩子机器上的空转成本"之间取平衡 */
    private const val INTERVAL_MS = 2_500L

    /** 后台读取被拒时的日志节流：无钩子的机器上每次轮询都会被拒，不能刷屏 */
    private const val DENIAL_LOG_INTERVAL_MS = 60_000L

    @Volatile
    private var lastDenialLogAt = 0L

    /** 读取当前剪贴板文本。被系统拒绝/为空/非文本时返回 null。 */
    fun readText(ctx: Context): String? {
        return try {
            val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return null
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount == 0) return null
            // 与无障碍侧同一规则：只认真正的文本条目，不用 coerceToText()
            clip.getItemAt(0).text?.toString()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 在 [scope] 里启动轮询。返回的 Job 随 scope 取消而结束；
     * 重复调用由调用方负责先取消旧 Job（SyncService 会处理）。
     */
    fun start(scope: kotlinx.coroutines.CoroutineScope, appContext: Context): Job =
        scope.launch(Dispatchers.IO) {
            // 与 ClipboardWriter.registerExisting 同一语义：启动前已存在的内容不补发
            registerExisting(appContext)
            Log.i(TAG, "直读轮询已启动（间隔 ${INTERVAL_MS}ms）")
            StatusHolder.addDiag("LSPosed 直读轮询已启动")

            while (isActive) {
                delay(INTERVAL_MS)
                if (!ClipClient.connected) continue

                val text = readText(appContext)
                if (text == null) {
                    logDenialThrottled()
                    continue
                }

                val hash = Hashing.sha256(text)
                if (HashCache.contains(hash)) continue

                HashCache.add(hash)
                val ok = ClipClient.sendText(text, ClipOrigin.CLIPBOARD)
                Log.i(TAG, "直读上行：${text.length} 字，成功=$ok")
                StatusHolder.addDiag(if (ok) "✅ 直读上行：${text.length} 字" else "❌ 直读上行失败")
                StatusHolder.statusText.value =
                    if (ok) "已同步本机复制的内容" else "同步失败（未连接）"
            }
        }

    /** 启动时登记既有剪贴板内容，避免历史内容被轮询补发 */
    private fun registerExisting(ctx: Context) {
        val text = readText(ctx) ?: return
        HashCache.add(Hashing.sha256(text))
        Log.i(TAG, "启动时登记既有剪贴板内容（${text.length} 字），不补发")
    }

    private fun logDenialThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastDenialLogAt < DENIAL_LOG_INTERVAL_MS) return
        lastDenialLogAt = now
        Log.i(TAG, "后台读取被拒或剪贴板为空（若未启用 LSPosed 模块，此路预期不通）")
    }
}
