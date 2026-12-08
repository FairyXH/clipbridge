package com.clipbridge.app.service

import android.content.Context
import android.util.Log
import com.clipbridge.app.data.Prefs
import com.clipbridge.app.data.StatusHolder
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * **Root 进程看门狗**：一个由 root 拉起的独立 shell 循环，每 3 秒检查一次
 * 本应用进程是否存活；不在就用 `am start-foreground-service` 拉回来。
 *
 * ## 为什么需要它
 *
 * 现有的保活手段（START_STICKY、看门狗闹钟、Hook 跳过进程清理）都在
 * **应用进程内**或依赖系统组件配合，覆盖不了两类场景：
 *
 *   1. 冻结类工具（黑阈/冰箱）的批量 force-stop —— 包进入 stopped 状态后
 *      `startService` 全部失效，闹钟和 Hook 都救不回来；
 *   2. 锁屏期 ColorOS 的激进清理 —— 进程被杀后没有任何拉起动作。
 *
 * Root shell 独立于应用进程存活，应用死循环检查不受 stopped 状态影响：
 * `am start-foreground-service` 以 root 身份执行可以带
 * FLAG_INCLUDE_STOPPED_PACKAGES 语义拉起 stopped 包；实在拉不起服务时
 * 退一步 `am start` 打开 MainActivity —— 显式启动 Activity 能清除
 * stopped 状态，应用 onCreate 会照常把服务带起来。
 *
 * ## 生命周期
 *
 * 循环以独立 root 进程运行，**应用进程死亡后它继续活着**（这正是它的价值）。
 * 停止方式是写一个标志文件：循环每轮检查到标志就自杀。这样无论进程怎么死、
 * 谁来停，停止路径都只有一条且可靠。
 *
 * 防重复：循环启动时把自己的 pid 写进 pid 文件；再次调用 [ensureStarted]
 * 时发现 pid 仍存活就不再起新循环。
 */
object RootWatchdog {

    private const val TAG = "ClipBridgeRWD"

    /** 停止标志与 pid 记录，放在 /data/local/tmp（root 可写、重启自然清理） */
    private const val STOP_FLAG = "/data/local/tmp/.cb_wd_stop"
    private const val PID_FILE = "/data/local/tmp/.cb_wd.pid"

    /** 检查间隔，与"进程不在即拉起"的响应时间一致 */
    private const val INTERVAL_SECONDS = 3

    private val shellRef = AtomicReference<Process?>(null)

    fun ensureStarted(ctx: Context) {
        if (!Prefs.isBackgroundProtectEnabled(ctx)) return
        if (!Prefs.hasToken(ctx)) return
        if (shellRef.get()?.isAlive == true) return

        // 已有旧循环在跑（应用重启过，shellRef 是空的但 root 循环还在）
        val old = run("cat $PID_FILE 2>/dev/null")
        if (old.second.isNotBlank()) {
            val pid = old.second.trim().toIntOrNull()
            if (pid != null && isPidAlive(pid)) {
                Log.i(TAG, "root 看门狗已在运行（pid=$pid），不重复启动")
                return
            }
        }

        ensureAccessibilityEnabled()

        run("rm -f $STOP_FLAG")
        val pkg = ctx.packageName
        // 生成给 root shell 的脚本。注意转义规则：Kotlin 里
        //   \$  →  字面 $（让运行时 shell 展开变量）
        //   \"  →  字面 "
        val script = buildString {
            append("PKG=$pkg; ")
            append("SVC=\$PKG/.service.SyncService; ")
            append("ACT=\$PKG/com.clipbridge.app.service.ClipboardAccessibilityService; ")
            append("echo \$\$ > $PID_FILE; ")
            append("while true; do ")
            append("if [ -f $STOP_FLAG ]; then rm -f $STOP_FLAG $PID_FILE; exit 0; fi; ")

            // 无障碍保持开启：ROM/清理工具可能把它关掉，每轮核对补写。
            //
            // ⚠️ 两个血泪教训，改动前必读：
            //   1. 列表分隔符是【冒号】，不是逗号。逗号会把相邻组件拼成一个
            //      非法 ComponentName，AMS 解析失败整个列表被归一化丢弃，
            //      全系统的无障碍服务跟着疯狂重绑。
            //   2. settings put 即使值没变也会触发 AMS 重建全部绑定。
            //      所以必须先比对，无变化时【零写入】—— 每轮盲写就是
            //      每 3 秒重启一次全设备无障碍。
            append("CUR=\$(settings get secure enabled_accessibility_services 2>/dev/null); ")
            // 兼容修复：历史上误写入的逗号统一归一为冒号，"null" 视为空
            append("CLEAN=\$(printf '%s' \"\$CUR\" | tr ',' ':' | sed -e 's/null//' -e 's/^://' -e 's/:\$//'); ")
            append("case \":\$CLEAN:\" in *\":\$ACT:\"*) NEW=\$CLEAN ;; *) NEW=\$CLEAN:\$ACT ;; esac; ")
            append("if [ \"\$NEW\" != \"\$CUR\" ]; then ")
            append("settings put secure enabled_accessibility_services \"\$NEW\"; ")
            append("settings put secure accessibility_enabled 1; ")
            append("fi; ")

            // 进程不在：先直拉服务；失败（stopped 状态等）退一步发唤醒广播，
            // FLAG_INCLUDE_STOPPED_PACKAGES 能到达 stopped 包，
            // BootReceiver 收到后把服务带起来。全程不弹任何界面。
            append("if ! pidof \$PKG >/dev/null 2>&1; then ")
            append("am start-foreground-service --user 0 -n \$SVC >/dev/null 2>&1; ")
            append("if ! pidof \$PKG >/dev/null 2>&1; then ")
            append("am broadcast --user 0 -a com.clipbridge.app.action.ROOT_WAKE ")
            append("-p \$PKG --include-stopped-packages >/dev/null 2>&1; ")
            append("fi; ")
            append("fi; ")
            append("sleep $INTERVAL_SECONDS; ")
            append("done")
        }

        return try {
            val p = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .start()
            shellRef.set(p)
            Log.i(TAG, "root 看门狗已启动（每 ${INTERVAL_SECONDS}s 巡检）")
            StatusHolder.addDiag("✅ Root 看门狗已启动（每 ${INTERVAL_SECONDS}s 巡检拉活）")
        } catch (e: Exception) {
            Log.w(TAG, "root 看门狗启动失败：${e.javaClass.simpleName}", e)
            StatusHolder.addDiag("⚠️ Root 看门狗启动失败：${e.message}")
        }
    }

    /**
     * Root 自动开启无障碍服务（幂等，仅在缺失时写入）。
     *
     * 为什么要它：同步的上行路径之一挂在无障碍服务上，而 ColorOS 的
     * "清理/加速"喜欢把无障碍整体关掉（现象是 Binding services 里没有
     * 本应用）。
     *
     * ⚠️ 分隔符是【冒号】；逗号会拼出非法组件导致 AMS 丢弃整个列表。
     * 写入前必须比对，无变化零写入 —— settings put 即使值相同也会
     * 触发 AMS 重绑全部无障碍服务。
     */
    private fun ensureAccessibilityEnabled() {
        val component = "com.clipbridge.app/com.clipbridge.app.service.ClipboardAccessibilityService"
        val cur = run("settings get secure enabled_accessibility_services").second.trim()
        val clean = cur.replace(',', ':')
            .removePrefix("null")
            .trimStart(':')
            .trimEnd(':')
        val needsUpdate = when {
            clean.split(':').contains(component) -> false
            else -> true
        }
        val newList = when {
            clean.isEmpty() -> component
            needsUpdate -> "$clean:$component"
            else -> clean
        }
        if (needsUpdate) {
            run("settings put secure enabled_accessibility_services \"$newList\"")
            run("settings put secure accessibility_enabled 1")
            Log.i(TAG, "无障碍服务已通过 root 开启")
            StatusHolder.addDiag("✅ Root 已自动开启无障碍服务")
        } else {
            // 列表里已有：总开关可能仍被关，单独核对
            val enabled = run("settings get secure accessibility_enabled").second.trim()
            if (enabled != "1") {
                run("settings put secure accessibility_enabled 1")
                Log.i(TAG, "无障碍总开关已重新开启")
            }
        }
    }

    /** 写停止标志；循环最多在下一轮（≤3s）内退出 */
    fun stop() {
        run("touch $STOP_FLAG")
        shellRef.getAndSet(null)?.let { p ->
            p.destroyForcibly() // 循环靠标志文件优雅退出，这里只是加速回收 su 前端
        }
        Log.i(TAG, "root 看门狗已请求停止")
    }

    /** 是否已有循环在跑（用于设置页展示） */
    fun isRunning(): Boolean {
        if (shellRef.get()?.isAlive == true) return true
        val pid = run("cat $PID_FILE 2>/dev/null").second.trim().toIntOrNull() ?: return false
        return isPidAlive(pid)
    }

    private fun isPidAlive(pid: Int): Boolean =
        run("[ -d /proc/$pid ] && echo alive").second.contains("alive")

    private fun run(command: String): Pair<Int, String> = try {
        val p = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        if (!p.waitFor(5, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            -1 to ""
        }
        p.inputStream.bufferedReader().use { it.readText() }.let { p.exitValue() to it }
    } catch (e: Exception) {
        Log.w(TAG, "su 命令失败：${e.javaClass.simpleName}", e)
        -1 to ""
    }
}
