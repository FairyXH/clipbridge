package com.clipbridge.app.service

import android.content.Context
import android.util.Log
import com.clipbridge.app.data.StatusHolder
import java.util.concurrent.TimeUnit

/**
 * Root 增强读取。
 *
 * ## 先说清楚一件事：root 并不能"绕过"剪贴板限制
 *
 * Android 10 起，读取剪贴板由 system_server 的
 * `ClipboardService.clipboardAccessAllowed(op, pkg, attributionTag, uid, userId, …)` 把关，
 * 放行条件只有这几条：
 *
 *   · 调用方持有 `READ_CLIPBOARD_IN_BACKGROUND`（signature|privileged，只能靠系统签名/priv-app）
 *   · 调用方是该用户的默认输入法
 *   · 调用方 uid 拥有窗口焦点
 *   · 调用方是 ContentCapture / Autofill 服务
 *   · 最后还要 appops 的 OP_READ_CLIPBOARD 为 allow
 *
 * 这段逻辑里**没有** `Process.ROOT_UID` / `Process.SYSTEM_UID` 的豁免，
 * 所以"用 su 起一个 uid=0 的进程去读"在原生 Android 上同样会被拒；
 * 而 `cmd clipboard get` 在 API 29+ 直接输出 "No shell command implementation"。
 *
 * ## 那这个类还有什么用
 *
 * 它不声称能提权，只把 root 环境下**可能有效**的旁路逐条试一遍，并且全程只记录
 * 诊断、不伪造内容（拿不到就是拿不到，宁可漏同步）：
 *
 *   1. `appops set <包名> READ_CLIPBOARD allow`
 *      部分 OEM 把门控做在 appops 上，放行之后应用自己那次普通读取就能成功。
 *      这是唯一可能真正解决问题的路径。
 *   2. `cmd clipboard get`
 *      少数 ROM/版本保留了该命令。
 *   3. `content query --uri content://clipboard --projection text`
 *      仅 Android 9 及以下存在该 provider。
 *
 * 三条都失败时会写一条明确的诊断，提示需要走"系统特权应用"方案
 * （把 APK 装进 priv-app 并授予 READ_CLIPBOARD_IN_BACKGROUND），而不是继续怀疑配置。
 */
object RootClipboard {

    private const val TAG = "ClipBridgeRoot"

    /** su 调用超时。超时说明没拿到授权或 rom 弹窗卡住，按失败处理。 */
    private const val TIMEOUT_MS = 1500L

    /** 三态缓存：null = 还没测过 */
    @Volatile
    private var available: Boolean? = null

    /** appops 是否已经尝试放行过（只做一次，避免每次检查都起 su） */
    @Volatile
    private var appOpsPrimed = false

    /** 一条 root 读取结果：命中的正文与来源，便于诊断里区分走通了哪条路 */
    data class RootRead(val text: String, val method: String)

    /** root 是否可用（su 能执行且返回 uid=0）。结果缓存在内存里。 */
    fun isAvailable(): Boolean {
        available?.let { return it }
        val (code, out) = run("id")
        val ok = code == 0 && out.contains("uid=0")
        available = ok
        return ok
    }

    /** 让 UI 在用户重新开关时重置缓存（例如刚授权了 su） */
    fun resetAvailabilityCache() {
        available = null
        appOpsPrimed = false
    }

    /**
     * 用 root 放行 appops 里的 OP_READ_CLIPBOARD，并记录结果。
     *
     * 只执行一次。失败不是错误 —— 原生 Android 本来就不看这个开关。
     */
    fun primeAppOps(ctx: Context) {
        if (appOpsPrimed) return
        appOpsPrimed = true
        if (!isAvailable()) {
            StatusHolder.addDiag("Root 模式：su 不可用（未授权或未 root）")
            return
        }
        val pkg = ctx.packageName
        val (code, out) = run("cmd appops set $pkg READ_CLIPBOARD allow")
        val tail = out.trim().lineSequence().lastOrNull().orEmpty().take(80)
        Log.i(TAG, "appops prime code=$code out=$tail")
        if (code == 0 && !out.contains("Error", true) && !out.contains("Exception", true)) {
            StatusHolder.addDiag("Root 模式：已尝试 appops 放行 READ_CLIPBOARD")
        } else {
            StatusHolder.addDiag("Root 模式：appops 放行失败（$tail）")
        }
    }

    /**
     * 依次尝试命令层旁路，返回第一条拿到的文本。
     *
     * 注意：这里**不做**任何猜测性解析（比如从 dumpsys 里抠字符串）——
     * 解析错就会把用户没复制的东西发出去，违反"宁可漏同步也不伪造内容"的底线。
     */
    fun readText(): RootRead? {
        if (!isAvailable()) return null

        // ① cmd clipboard get —— 少数 ROM 支持；不支持的机器会打印
        //    "No shell command implementation" 或以空输出 + 0 退出码结束，
        //    两种情况都必须判为失败，否则会把空串当成"剪贴板为空"。
        val (c1, o1) = run("cmd clipboard get")
        val t1 = o1.trim()
        if (c1 == 0 && t1.isNotEmpty() &&
            !t1.contains("No shell command", true) &&
            !t1.contains("Unknown command", true) &&
            !t1.contains("Exception", true)
        ) {
            Log.i(TAG, "cmd clipboard get 命中，${t1.length} 字")
            return RootRead(t1, "cmd clipboard get")
        }

        // ② 旧版 provider（Android 9 及以下）
        val (c2, o2) = run("content query --uri content://clipboard --projection text")
        if (c2 == 0 && o2.contains("text=")) {
            val v = o2.substringAfterLast("text=").trim().trim('"')
            if (v.isNotEmpty() && !v.equals("null", true)) {
                Log.i(TAG, "content://clipboard 命中，${v.length} 字")
                return RootRead(v, "content provider")
            }
        }

        StatusHolder.addDiag("Root 模式：命令层读取不可用（该 ROM 未开放旁路）")
        return null
    }

    /**
     * 执行一条 shell 命令（经 su）。返回 (退出码, 合并后的输出)。
     *
     * 超时直接强杀：su 弹窗未处理或守护进程卡住时不能让同步线程一直挂着。
     */
    private fun run(command: String): Pair<Int, String> {
        return try {
            val p = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            if (!p.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
                return -1 to ""
            }
            val out = p.inputStream.bufferedReader().use { it.readText() }
            p.exitValue() to out
        } catch (e: Exception) {
            Log.w(TAG, "执行 su 命令失败：${e.javaClass.simpleName}", e)
            -1 to ""
        }
    }
}
