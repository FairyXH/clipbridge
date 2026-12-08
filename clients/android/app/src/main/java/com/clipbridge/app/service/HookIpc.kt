package com.clipbridge.app.service

import android.content.Context
import android.util.Log
import com.clipbridge.app.data.ClipOrigin
import com.clipbridge.app.data.HashCache
import com.clipbridge.app.data.Hashing
import com.clipbridge.app.data.StatusHolder
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * LSPosed 直推通道的 **App 端**。
 *
 * Hook（system_server 里的 ClipBridgeXposedModule）捕获到剪贴板写入后，
 * 直接用 `startService` 把内容作为 Intent extra 投递到 [SyncService]。
 * 选这条路而不是广播，是因为广播会多出一个可被 ROOT 检测手段观察到的
 * 系统事件，而一次定向 `startService` 既能传数据、又能把进程叫醒。
 *
 * 载荷格式（与 Hook 侧 `buildPayload` 逐字对应）：
 *
 * ```json
 * {"msgId":"…","ts":1765…,"hash":"<sha256>","size":123,"text":"正文"}
 * ```
 *
 * `text` 缺省时表示"内容过大，只发了标记"：此时自行读一次剪贴板并核对哈希，
 * 读到的内容和标记对不上就说明剪贴板已被后续写入覆盖，直接放弃 —— 猜内容
 * 会把别人的剪贴板发上去。
 */
object HookIpc {

    private const val TAG = "ClipBridgeHookIpc"

    /**
     * 上行是阻塞网络调用，而入口在 `Service.onStartCommand`（主线程），
     * 直接调会抛 NetworkOnMainThreadException。统一丢到单线程队列顺序处理，
     * 顺带保证"先读到先发"的顺序。
     */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hook-ipc").apply { isDaemon = true }
    }

    /** 供 [SyncService] 从 Intent extra 转交载荷 */
    fun handlePayload(ctx: Context, json: String?) {
        if (json.isNullOrEmpty()) return
        val app = ctx.applicationContext
        worker.execute { handle(json, app) }
    }

    private fun handle(json: String, appContext: Context) {
        runCatching {
            val o = JSONObject(json)
            val hash = o.optString("hash")
            val src = o.optString("src").ifEmpty { "未知来源" }
            Log.i(TAG, "收到 Hook 载荷：hash=${hash.take(12)}… size=${o.optInt("size")} src=$src")
            if (hash.isEmpty() || HashCache.contains(hash)) {
                Log.i(TAG, "直推去重跳过（已同步过）：src=$src")
                return
            }

            var text = o.optString("text")

            if (text.isEmpty()) {
                text = ClipboardPoller.readText(appContext) ?: run {
                    Log.w(TAG, "载荷无正文且本机读取失败，放弃：src=$src")
                    return
                }
                if (Hashing.sha256(text) != hash) {
                    Log.i(TAG, "标记与当前剪贴板不符（已被覆盖），跳过：src=$src")
                    return
                }
            }

            HashCache.add(hash)
            val ok = ClipClient.sendText(text, ClipOrigin.CLIPBOARD)
            Log.i(TAG, "Hook 直推上行：${text.length} 字，成功=$ok，src=$src")
            StatusHolder.addDiag(
                if (ok) "✅ Hook 直推上行：${text.length} 字（$src）" else "❌ Hook 直推上行失败（$src）"
            )
            StatusHolder.statusText.value =
                if (ok) "已同步本机复制的内容" else "同步失败（未连接）"
        }.onFailure {
            Log.w(TAG, "处理 Hook 直推失败", it)
        }
    }
}
