package com.clipbridge.app.xposed

import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Method

/**
 * ClipBridge 的 LSPosed 增强（libxposed API 102）。
 *
 * 作用域只有 `system`（system_server），这一点是刻意的：
 *
 * 剪贴板读取限制是在 system_server 里判定的。AOSP 的
 * `com.android.server.clipboard.ClipboardService.clipboardAccessAllowed(...)`
 * 只放行「拥有焦点的应用 / 默认输入法 / ContentCapture / Autofill /
 * 持 READ_CLIPBOARD_IN_BACKGROUND」，并且**没有 root uid 豁免** ——
 * 所以无论是 su 命令还是 hook 自己的应用进程，都读不到正文。
 * 唯一有效的做法是把这道判定在 system_server 内部改写掉：只有在这里，
 * 调用方的包名才作为参数传进来，可以精确地只放行本应用。
 *
 * 顺带做的一件保活：AMS 按包名清理进程时跳过本应用（只匹配本包名，
 * 不影响其他应用；不碰 forceStopPackageLocked，避免妨碍正常卸载）。
 */
class ClipBridgeXposedModule : XposedModule() {

    companion object {
        private const val TAG = "ClipBridgeXposed"

        /** 需要放行的包名（release 与 debug 两种后缀） */
        private val TARGET_PACKAGES = setOf("com.clipbridge.app", "com.clipbridge.app.debug")

        /**
         * ClipboardService 的类名。
         * Android 10 起是 com.android.server.clipboard.ClipboardService；
         * 更早的版本在 com.android.server.ClipboardService。两个都试，取存在的那个。
         */
        private val CLIPBOARD_SERVICE_CLASSES = listOf(
            "com.android.server.clipboard.ClipboardService",
            "com.android.server.ClipboardService",
        )

        private const val AMS_CLASS = "com.android.server.am.ActivityManagerService"
    }

    @Volatile
    private var installed = false

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        // 框架已接管，这里只留一条启动痕迹，方便在 LSPosed 日志里确认模块被加载。
        Log.i(TAG, "module loaded")
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (installed) return
        installed = true
        val loader = param.classLoader
        hookClipboardAccess(loader)
        hookProcessKeepAlive(loader)
    }

    // ---------- 剪贴板：按包名放行读取 ----------

    private fun hookClipboardAccess(loader: ClassLoader) {
        var hooked = 0
        for (className in CLIPBOARD_SERVICE_CLASSES) {
            val type = runCatching { Class.forName(className, false, loader) }.getOrNull()
            if (type == null) {
                Log.w(TAG, "class not found: $className")
                continue
            }
            // 不同 Android 版本这个方法签名在变（多了 attributionTag / deviceId），
            // 所以不写死参数表，按方法名全部挂钩，再在回调里按"实参里有没有本包名"判断。
            type.declaredMethods
                .filter { it.name == "clipboardAccessAllowed" }
                .forEach { method ->
                    if (hookAsAllowForTarget(method)) hooked++
                }
        }
        if (hooked == 0) {
            Log.w(TAG, "clipboardAccessAllowed not hooked (ROM 可能改了实现)")
        } else {
            Log.i(TAG, "clipboardAccessAllowed hooked: $hooked overload(s)")
        }
    }

    /**
     * 把 [method] 挂上：实参中出现本应用包名时直接返回 true，否则走原逻辑。
     *
     * 只在实参里精确匹配包名，不用 uid —— uid 在 system_server 里还要换算，
     * 而包名字符串是判定函数自己拿到的入参，最直接也最不容易误伤。
     */
    private fun hookAsAllowForTarget(method: Method): Boolean = runCatching {
        method.isAccessible = true
        hook(method).intercept { chain ->
            val caller = chain.args.firstOrNull { it is String && it in TARGET_PACKAGES } as String?
            if (caller != null) {
                true
            } else {
                chain.proceed()
            }
        }
        Log.i(
            TAG,
            "hooked ${method.declaringClass.simpleName}#${method.name}(${method.parameterTypes.joinToString { it.simpleName }})"
        )
        true
    }.getOrElse {
        Log.w(TAG, "hook failed ${method.declaringClass.name}#${method.name}", it)
        false
    }

    // ---------- 保活：按包名清理进程时跳过本应用 ----------

    private fun hookProcessKeepAlive(loader: ClassLoader) {
        val type = runCatching { Class.forName(AMS_CLASS, false, loader) }.getOrNull()
        if (type == null) {
            Log.w(TAG, "AMS class not found")
            return
        }
        // 只截这两类"按包名/进程名杀进程"的入口。
        // 刻意不碰 forceStopPackageLocked：用户从系统设置里「强行停止」、
        // 以及卸载流程都会走它，拦住会妨碍正常卸载。
        val targets = type.declaredMethods.filter {
            it.name == "killPackageProcessesLSP" || it.name == "killApplicationProcess"
        }
        for (method in targets) {
            runCatching {
                method.isAccessible = true
                hook(method).intercept { chain ->
                    val ourProcess = chain.args.any { arg ->
                        arg is String && (arg == "com.clipbridge.app" || arg.startsWith("com.clipbridge.app:"))
                    }
                    if (ourProcess) {
                        defaultValue(method.returnType)
                    } else {
                        chain.proceed()
                    }
                }
                Log.i(TAG, "keep-alive hooked ${method.name}(${method.parameterTypes.joinToString { it.simpleName }})")
            }.onFailure {
                Log.w(TAG, "keep-alive hook failed ${method.name}", it)
            }
        }
    }

    /** 跳过原方法时，按返回类型给出一个安全的默认值 */
    private fun defaultValue(type: Class<*>): Any? = when (type) {
        Void.TYPE -> null
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Character.TYPE -> ' '
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        else -> null
    }
}
