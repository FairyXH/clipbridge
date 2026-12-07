package com.clipbridge.app.xposed

import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Method

/**
 * ClipBridge 的 LSPosed 增强（libxposed API 102）。
 *
 * 作用域只有 `system`（system_server）：剪贴板读取限制就是在那里判定的，
 * 只有在那里调用方包名才作为入参传进来，才能精确地只放行本应用。
 *
 * ## 适配范围：Android 12 ~ 17（原生 AOSP 钩点）
 *
 * 两个钩点在 12~17 上参数位置稳定（已在一台 HyperOS/Android 15 真机的
 * services.jar 上用 dexdump 核对过）：
 *
 * 1. `ClipboardService#clipboardAccessAllowed`
 *      12/13: (int op, String pkg, String tag, int uid, int userId, boolean shouldNoteOp)
 *      14+:   (int op, String pkg, String tag, int uid, int userId, int deviceId, boolean shouldNoteOp)
 *      —— callingPackage 恒为**参数 1**；读操作被它放行，写操作本来就不限制。
 *      匹配规则：方法名 + 形状（p[0]=int, p[1]=String），不写死参数表；
 *      实参 1 等于本应用包名 → 直接返回 true，其余调用走原逻辑。
 *
 * 2. `ActivityManagerService#killPackageProcessesLSP` / `#killApplicationProcess`
 *      —— 包名/进程名恒为**参数 0**；命中本应用时跳过清理，返回安全默认值。
 *      刻意不碰 forceStopPackage：用户从设置「强行停止」与卸载流程都走它。
 *
 * 为什么不按 uid 匹配：system_server 里 uid → 包名要再查 PackageManager，
 * 而包名就是判定函数自己的入参；且 Binder 层的 callingPackage 会被
 * AppOps.noteOp 按 uid 校验归属，第三方无法伪造我们的包名。
 */
class ClipBridgeXposedModule : XposedModule() {

    companion object {
        private const val TAG = "ClipBridgeXposed"

        /**
         * ClipboardService 的类名。
         * Android 10 起是 com.android.server.clipboard.ClipboardService；
         * 更早的版本在 com.android.server.ClipboardService。两个都试，取存在的那个。
         */
        private val CLIPBOARD_SERVICE_CLASSES = listOf(
            "com.android.server.clipboard.ClipboardService",
            "com.android.server.ClipboardService",
        )

        private const val CLIPBOARD_METHOD = "clipboardAccessAllowed"
        private const val AMS_CLASS = "com.android.server.am.ActivityManagerService"

        /** 保活相关的进程清理入口（参数 0 是包名/进程名） */
        private val KILL_METHODS = setOf("killPackageProcessesLSP", "killApplicationProcess")
    }

    /**
     * 需要放行的包名，运行时取自本模块 APK 自己（getModuleApplicationInfo）。
     *
     * 不写死包名集合的原因：release 与 debug 是两个 applicationId，写死集合会让
     * release 构建也放行 ".debug" 变体 —— 而第三方完全可以故意安装一个叫
     * com.clipbridge.app.debug 的应用来蹭这份放行。每个 APK 只认自己的包名，
     * 白名单面最小。
     */
    @Volatile
    private var targetPackages: Set<String> = emptySet()

    @Volatile
    private var installed = false

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        targetPackages = setOfNotNull(
            runCatching { getModuleApplicationInfo().packageName }.getOrNull()
        )
        if (targetPackages.isEmpty()) {
            // 框架没提供自身信息时退回静态集合并大声记录 —— 宁可保守放行两个
            // 自家变体，也不能让模块静默失效。
            targetPackages = setOf("com.clipbridge.app", "com.clipbridge.app.debug")
            Log.w(TAG, "getModuleApplicationInfo 不可用，退回静态包名集合")
        }
        Log.i(TAG, "module loaded, target=$targetPackages")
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
            for (method in type.declaredMethods) {
                if (method.name != CLIPBOARD_METHOD) continue
                val p = method.parameterTypes
                // Android 12~17 两种签名都以 (int op, String callingPackage, …) 开头；
                // 形状不符说明该 ROM 改了实现，宁可跳过也不盲挂。
                if (p.size >= 6 && p[0] == Int::class.javaPrimitiveType && p[1] == String::class.java) {
                    if (hookAsAllowForTarget(method)) hooked++
                } else {
                    Log.w(
                        TAG,
                        "skip unexpected signature ${method.name}(${p.joinToString { it.simpleName }})"
                    )
                }
            }
        }
        if (hooked == 0) {
            Log.w(TAG, "no $CLIPBOARD_METHOD hooked —— 该 ROM 可能改了实现，后台读取保持系统限制")
        } else {
            Log.i(TAG, "clipboard gate hooked: $hooked overload(s)")
        }
    }

    /** 挂上 [method]：参数 1（callingPackage）等于本应用包名时返回 true，否则走原逻辑。 */
    private fun hookAsAllowForTarget(method: Method): Boolean = runCatching {
        method.isAccessible = true
        hook(method).intercept { chain ->
            val caller = chain.getArg(1) as? String
            if (caller != null && caller in targetPackages) {
                true
            } else {
                chain.proceed()
            }
        }
        Log.i(
            TAG,
            "hooked ${method.declaringClass.simpleName}#${method.name}(" +
                method.parameterTypes.joinToString { it.simpleName } + ")"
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
        for (method in type.declaredMethods) {
            if (method.name !in KILL_METHODS) continue
            // 两个方法的参数 0 都是包名/进程名（已在该 ROM services.jar 上核对）
            if (method.parameterTypes.firstOrNull() != String::class.java) continue
            runCatching {
                method.isAccessible = true
                hook(method).intercept { chain ->
                    val name = chain.getArg(0) as? String
                    val ours = name != null &&
                        targetPackages.any { name == it || name.startsWith("$it:") }
                    if (ours) {
                        Log.d(TAG, "skip process cleanup for $name")
                        defaultValue(method.returnType)
                    } else {
                        chain.proceed()
                    }
                }
                Log.i(
                    TAG,
                    "keep-alive hooked ${method.name}(" +
                        method.parameterTypes.joinToString { it.simpleName } + ")"
                )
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
