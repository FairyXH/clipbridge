package com.clipbridge.app.xposed

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Method
import java.security.MessageDigest
import org.json.JSONObject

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
 * 3. `ActivityRecord#reportScreenCaptured`（Android 14+ 截屏检测回调分发点）
 *      —— system_server 在某窗口被截屏后经它通知该窗口注册的
 *      `Activity.ScreenCaptureCallback`（受 DETECT_SCREEN_CAPTURE 权限保护）。
 *      窗口不属于本应用时直接跳过，第三方拿不到"被截屏"事件；
 *      截图本身照常落相册，本应用的 MediaStore 监听不受影响。
 *
 * 为什么不按 uid 匹配：system_server 里 uid → 包名要再查 PackageManager，
 * 而包名就是判定函数自己的入参；且 Binder 层的 callingPackage 会被
 * AppOps.noteOp 按 uid 校验归属，第三方无法伪造我们的包名。
 *
 * ## Hook → App 的投递方式
 *
 * 用一次定向 `startService`，把内容放进 Intent extra。理由是它同时完成
 * 两件事：传数据 + 把可能已经不在的进程拉起来。没有用广播（会多出一个
 * 可被 ROOT 检测观察的系统事件），也没有用 libxposed 的 remote
 * preferences（它的 binder 由本应用自己的 `XposedProvider` 接收，落在
 * **应用进程**，system_server 里的 Hook 写了也未必到得了）。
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

        /** Android 14+ 截屏检测回调分发点（ActivityRecord 内 public 方法） */
        private const val AMS_RECORD_CLASS = "com.android.server.wm.ActivityRecord"
        private const val SCREENSHOT_REPORT_METHOD = "reportScreenCaptured"

        // ---------- Hook → App 的 Intent 约定 ----------
        // 必须与 SyncService.EXTRA_HOOK_CLIP / EXTRA_HOOK_BOOT 逐字一致。

        // Extra key name: "com.clipbridge.app.extra.SHOT_URI" — see SyncService.

        private const val EXTRA_HOOK_CLIP = "com.clipbridge.app.extra.HOOK_CLIP"
        private const val EXTRA_HOOK_BOOT = "com.clipbridge.app.extra.HOOK_BOOT"
        private const val EXTRA_SHOT_URI = "com.clipbridge.app.extra.SHOT_URI"

        private const val SERVICE_CLASS_SUFFIX = ".service.SyncService"

        /**
         * 超过该长度的文本不内联进 Intent，只发标记让 App 自行读取。
         *
         * 上限来自 Binder 事务：String extra 按 UTF-16 序列化（2 字节/字符），
         * 而单个事务约 1MB。10 万字符 ≈ 200KB，留足余量。
         */
        private const val INLINE_TEXT_LIMIT = 100_000

        /** 一次写入会经过多个 internal 重载，同哈希短窗口内只推一次 */
        private const val WRITE_DEDUPE_MS = 1_500L

        /** 拉起/投递的最小间隔，避免连续复制把系统进程拖成忙等 */
        private const val SERVICE_START_MIN_INTERVAL_MS = 1_000L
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

    @Volatile
    private var lastPushedHash = ""

    @Volatile
    private var lastPushedAt = 0L

    @Volatile
    private var lastServiceStartAt = 0L

    /** 实际挂上的钩子数量，进开机信标 —— 0 说明钩点没匹配上 */
    @Volatile
    private var gateHooks = 0

    @Volatile
    private var writeHooks = 0

    @Volatile
    private var keepAliveHooks = 0

    @Volatile
    private var screenshotHooks = 0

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
        Log.i(
            TAG,
            "module loaded in ${param.processName} (systemServer=${param.isSystemServer}), " +
                "target=$targetPackages"
        )
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (installed) return
        installed = true
        val loader = param.classLoader

        gateHooks = hookClipboardAccess(loader)
        writeHooks = hookClipboardWrites(loader)
        keepAliveHooks = hookProcessKeepAlive(loader)
        screenshotHooks = hookScreenshotDetection(loader)

        // 投递专用线程：绝不能在 ClipboardService 的 binder 线程里同步调
        // startService —— 那会把原复制请求一起拖住。实测这台 ColorOS 上
        // AMS 锁会被广播调度循环长时间持有（Osense 统计日志），同步等待
        // 就成了 binder 线程级死等。后台线程排队等锁，原调用立即返回。
        val deliveryThread = HandlerThread("ClipBridgeHookDeliver").apply { start() }
        deliveryHandler = Handler(deliveryThread.looper)

        Log.i(
            TAG,
            "hooks installed: gate=$gateHooks write=$writeHooks keepAlive=$keepAliveHooks " +
                "screenshot=$screenshotHooks"
        )

        // 开机信标：让 App 侧能确认「本次开机 system_server 里确实装上了钩子」，
        // 而不只是「LSPosed 认得这个模块」。顺带把 App 进程拉起来。
        deliverBeaconWithRetry()
    }

    /** 已挂过钩子的包（systemui 只有一个进程，防重复安装） */
    private val hookedPackages = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * SystemUI 进程内：Hook 截图导出完成点。
     *
     * 作用域加入 com.android.systemui 后，模块随 SystemUI 进程加载；
     * 这里在导出完成瞬间拿到已提交的 MediaStore URI —— 不依赖目录、
     * 不依赖 MediaStore 通知时序、不依赖 IS_PENDING 轮询，是最快路径。
     *
     * 钩点依据（JADX 反编译本机 SystemUI 确认）：
     * `ImageExporter.export(...)` 返回 ListenableFuture，完成值
     * `Result{uri,...}` 在 `publishEntry`（IS_PENDING→0）之后构造，
     * 所以触发时文件必然已完整且可读。
     */
    override fun onPackageReady(
        param: io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
    ) {
        if (param.packageName != "com.android.systemui") return
        if (!hookedPackages.add(param.packageName)) return
        runCatching { hookScreenshotExport(param.classLoader) }
            .onFailure { Log.w(TAG, "screenshot export hook failed", it) }
    }

    private fun hookScreenshotExport(loader: ClassLoader) {
        val type = runCatching {
            Class.forName("com.android.systemui.screenshot.ImageExporter", false, loader)
        }.getOrNull() ?: run {
            Log.w(TAG, "ImageExporter not found in this SystemUI")
            return
        }
        var hooked = 0
        for (method in type.declaredMethods) {
            if (method.name != "export") continue
            if (method.parameterTypes.firstOrNull() != java.util.concurrent.Executor::class.java) continue
            runCatching {
                method.isAccessible = true
                hook(method).intercept { chain ->
                    val future = chain.proceed() ?: return@intercept null
                    // ListenableFuture 不在编译期类路径（SystemUI 运行时才有），
                    // 全程反射挂完成回调：完成时 publishEntry 已执行，
                    // URI 对应的行已提交可读。
                    val listener = Runnable {
                        runCatching {
                            val result = future.javaClass
                                .getMethod("get").invoke(future) ?: return@runCatching
                            val uri = runCatching {
                                result.javaClass.getMethod("getUri").invoke(result) as? android.net.Uri
                            }.recoverCatching {
                                result.javaClass.getField("uri").get(result) as? android.net.Uri
                            }.getOrNull() ?: return@runCatching
                            Log.i(TAG, "screenshot saved: $uri")
                            deliver(EXTRA_SHOT_URI, uri.toString(), force = false)
                        }.onFailure { Log.w(TAG, "screenshot push failed", it) }
                    }
                    future.javaClass
                        .getMethod("addListener", Runnable::class.java, java.util.concurrent.Executor::class.java)
                        .invoke(future, listener, Runnable::run)
                    future
                }
                hooked++
            }.onFailure { Log.w(TAG, "export hook failed ${method.name}", it) }
        }
        Log.i(TAG, "screenshot export hooked: $hooked overload(s)")
    }

    // ---------- 剪贴板：按包名放行读取 ----------

    /** @return 实际挂上的重载数量 */
    private fun hookClipboardAccess(loader: ClassLoader): Int {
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
        return hooked
    }

    /** 挂上 [method]：参数 1（callingPackage）等于本应用包名时返回 true，否则走原逻辑。 */
    private fun hookAsAllowForTarget(method: Method): Boolean = runCatching {
        method.isAccessible = true
        hook(method).intercept { chain ->
            val caller = chain.getArg(1) as? String
            if (caller != null && caller in targetPackages) {
                Log.i(TAG, "clipboard gate GRANT for $caller")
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

    // ---------- 直推：捕获剪贴板写入 → Intent 投递 ----------

    /**
     * 挂 `setPrimaryClipInternalLocked` 的所有重载（Android 12~17 均存在，
     * 参数 12/13 之前为 (ClipData, int, String)，14+ 起首参多了 per-user
     * Clipboard 持有对象）。它是所有写入路径的汇合点：普通应用写入、
     * 系统内部写入、以及我们自己的下行写入都会经过。
     *
     * @return 实际挂上的重载数量
     */
    private fun hookClipboardWrites(loader: ClassLoader): Int {
        var hooked = 0
        for (className in CLIPBOARD_SERVICE_CLASSES) {
            val type = runCatching { Class.forName(className, false, loader) }.getOrNull() ?: continue
            for (method in type.declaredMethods) {
                if (method.name != "setPrimaryClipInternalLocked") continue
                if (method.parameterTypes.none { it == ClipData::class.java }) continue
                val ok = runCatching {
                    method.isAccessible = true
                    hook(method).intercept { chain ->
                        val result = chain.proceed()
                        runCatching { onClipboardWritten(chain) }
                            .onFailure { Log.w(TAG, "直推处理失败", it) }
                        result
                    }
                    Log.i(
                        TAG,
                        "clipboard write hooked ${method.name}(" +
                            method.parameterTypes.joinToString { it.simpleName } + ")"
                    )
                    true
                }.getOrElse {
                    Log.w(TAG, "write hook failed ${method.name}", it)
                    false
                }
                if (ok) hooked++
            }
        }
        return hooked
    }

    /** 一次写入完成后的直推：取文本 → 组装载荷 → 投递给 App */
    private fun onClipboardWritten(chain: XposedInterface.Chain) {
        val clip = chain.args.filterIsInstance<ClipData>().firstOrNull() ?: return
        val text = extractText(clip) ?: return
        val hash = sha256Hex(text)

        // 同一次写入会先后经过多个 internal 重载；短窗口内同哈希只推一次
        val now = SystemClock.elapsedRealtime()
        if (hash == lastPushedHash && now - lastPushedAt < WRITE_DEDUPE_MS) return
        lastPushedHash = hash
        lastPushedAt = now

        val inline = text.length <= INLINE_TEXT_LIMIT
        val payload = JSONObject().apply {
            put("msgId", hash.take(16))
            put("ts", System.currentTimeMillis())
            put("hash", hash)
            put("size", text.length)
            put("src", describeWriter())
            if (inline) put("text", text)
        }.toString()

        // 投递异步化：binder 线程立即返回，微信/任意应用的复制不会被拖住。
        //载荷与信标在投递线程上串行执行，lastServiceStartAt 等状态无需加锁。
        deliveryHandler.post {
            val delivered = deliver(EXTRA_HOOK_CLIP, payload, force = false)
            if (delivered && beaconPending.get()) {
                // App 进程显然可启动了，顺手把还没送达的开机信标补上
                deliverBeaconWithRetry()
            }
            Log.i(
                TAG,
                "clip captured: ${text.length} 字 hash=${hash.take(12)}… " +
                    (if (inline) "inline" else "marker-only(过大)") +
                    ", delivered=$delivered"
            )
        }
    }

    /** 只认真正的文本条目；URI/图片条目走 App 原有的留档路径，不经直推 */
    private fun extractText(clip: ClipData): String? = runCatching {
        if (clip.itemCount == 0) return null
        val item = clip.getItemAt(0)
        if (item.uri != null) return null
        item.text?.toString()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun buildBeacon(): String = JSONObject().apply {
        put("ts", System.currentTimeMillis())
        put("hooks", gateHooks + writeHooks + keepAliveHooks + screenshotHooks)
        put("api", 102)
    }.toString()

    /** 信标是否已送达。送达前随剪贴板捕获捎带重试 + 定时重试。 */
    private val beaconPending = java.util.concurrent.atomic.AtomicBoolean(true)

    /** 投递专用后台线程的 Handler —— 所有 startService 都在这里排队执行 */
    private lateinit var deliveryHandler: Handler

    /**
     * 开机信标带重试投递。
     *
     * 设备锁屏期间 Android 15 拒绝启动 dataSync 前台服务，开机那一次投递
     * 大概率失败；信标又是一次性事件，错过就会让 App 状态判定永远停在
     * "被认出但没注入"。所以失败后每 60 秒重投，直到送达 —— App 进程一旦
     * 可启动（解锁后），信标即刻补达。代价可忽略：一次 startService 尝试。
     *
     * 全程跑在投递线程上，不占用 system_server 主线程。
     */
    private fun deliverBeaconWithRetry() {
        if (!beaconPending.get()) return
        val ok = deliver(EXTRA_HOOK_BOOT, buildBeacon(), force = true)
        if (ok) {
            beaconPending.set(false)
            Log.i(TAG, "开机信标已送达 App")
        } else {
            Log.d(TAG, "开机信标暂不可达（设备锁定或服务暂不可启），60s 后重试")
            deliveryHandler.postDelayed({ deliverBeaconWithRetry() }, 60_000L)
        }
    }

    /**
     * 用 system uid 从 system_server 拉起本应用的服务并投递载荷。
     *
     * 两种启动方式都试：普通 `startService` 不需要前台身份，失败代价最小；
     * 被 ROM 拒绝时退回 `startForegroundService` —— [EXTRA_HOOK_CLIP] 的处理
     * 入口在 `SyncService.onStartCommand`，那里第一件事就是 `startForeground`，
     * 满足 5 秒内转前台的硬要求。
     *
     * **必须清除 Binder 调用方身份**：拦截点执行时 Binder 线程上还是原写入方
     * 的 uid（实测出现过双开空间的 uid）。带着它去 `startService`，AMS 会按
     * 该 uid 做跨 user 校验并直接报 "not found"（对无权跨 user 的调用方刻意
     * 混淆成组件不存在）。先 `clearCallingIdentity` 让调用以 system_server
     * 自己的身份执行，投递与开机信标才能到达。
     *
     * @param force true 表示无视节流（开机信标必须立刻送达）
     * @return 是否至少有一种方式启动成功
     */
    private fun deliver(extraKey: String, extraValue: String, force: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastServiceStartAt < SERVICE_START_MIN_INTERVAL_MS) return false
        lastServiceStartAt = now

        val ctx = systemContext() ?: run {
            Log.w(TAG, "拿不到 systemContext，无法拉起 App")
            return false
        }
        val pkg = targetPackages.firstOrNull() ?: return false
        val intent = Intent()
            .setClassName(pkg, "$pkg$SERVICE_CLASS_SUFFIX")
            .putExtra(extraKey, extraValue)

        val token = Binder.clearCallingIdentity()
        try {
            val plain = runCatching { ctx.startService(intent) }.isSuccess
            if (plain) {
                Log.d(TAG, "已 startService 投递 $extraKey")
                return true
            }
            val fgs = runCatching { ctx.startForegroundService(intent) }.isSuccess
            if (fgs) {
                Log.d(TAG, "已 startForegroundService 投递 $extraKey")
            } else {
                Log.w(TAG, "投递 $extraKey 失败：startService 与 startForegroundService 均被拒绝")
            }
            return fgs
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    /**
     * 写入者归属：捕获点仍在原写入方的 Binder 身份下（clearCallingIdentity
     * 在 deliver 里才做），此刻的 callingUid 就是真正写剪贴板的应用。
     * 用于 App 端诊断显示"内容是谁写进来的"—— 分身/双开以 @u<userId> 区分。
     */
    private fun describeWriter(): String = runCatching {
        val uid = Binder.getCallingUid()
        val name = systemContext()?.packageManager?.getNameForUid(uid) ?: "uid$uid"
        "$name@u${uid / 100000}"
    }.getOrDefault("unknown")

    private fun systemContext(): Context? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
            .getMethod("currentActivityThread").invoke(null) ?: return null
        Class.forName("android.app.ActivityThread")
            .getMethod("getSystemContext").invoke(at) as Context
    }.getOrNull()

    private fun sha256Hex(text: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    // ---------- 保活：按包名清理进程时跳过本应用 ----------

    /**
     * @return 实际挂上的方法数量
     */
    private fun hookProcessKeepAlive(loader: ClassLoader): Int {
        val type = runCatching { Class.forName(AMS_CLASS, false, loader) }.getOrNull()
        if (type == null) {
            Log.w(TAG, "AMS class not found")
            return 0
        }
        var hooked = 0
        for (method in type.declaredMethods) {
            if (method.name !in KILL_METHODS) continue
            // 两个方法的参数 0 都是包名/进程名（已在该 ROM services.jar 上核对）
            if (method.parameterTypes.firstOrNull() != String::class.java) continue
            val ok = runCatching {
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
                true
            }.getOrElse {
                Log.w(TAG, "keep-alive hook failed ${method.name}", it)
                false
            }
            if (ok) hooked++
        }
        return hooked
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

    // ---------- 截屏检测屏蔽 ----------

    /**
     * 拦 [SCREENSHOT_REPORT_METHOD]：窗口不属于本应用时跳过通知。
     *
     * 这是 Android 14+ 截屏检测（`Activity.ScreenCaptureCallback`）在
     * system_server 侧的唯一分发点；跳过它，第三方应用的回调不会被触发，
     * 而截屏本身（落相册、通知）不受影响。本应用自己的窗口照常放行。
     *
     * @return 实际挂上的重载数量
     */
    private fun hookScreenshotDetection(loader: ClassLoader): Int {
        val type = runCatching { Class.forName(AMS_RECORD_CLASS, false, loader) }.getOrNull()
        if (type == null) {
            Log.w(TAG, "$AMS_RECORD_CLASS not found")
            return 0
        }
        var hooked = 0
        for (method in type.declaredMethods) {
            if (method.name != SCREENSHOT_REPORT_METHOD) continue
            val ok = runCatching {
                method.isAccessible = true
                hook(method).intercept { chain ->
                    val pkg = chain.thisObject?.let { ownerPackage(it) }
                    if (pkg != null && pkg in targetPackages) {
                        chain.proceed()
                    } else {
                        Log.d(TAG, "suppress screenshot notification for ${pkg ?: "<unknown>"}")
                        defaultValue(method.returnType)
                    }
                }
                Log.i(TAG, "screenshot detection hooked ${method.name}()")
                true
            }.getOrElse {
                Log.w(TAG, "screenshot hook failed ${method.name}", it)
                false
            }
            if (ok) hooked++
        }
        if (hooked == 0) {
            Log.w(TAG, "no $SCREENSHOT_REPORT_METHOD hooked —— 该 ROM 可能改了实现")
        }
        return hooked
    }

    /** 从 ActivityRecord 上取窗口所属包名（字段可见性随 ROM 有差异，两种取法都兜住） */
    private fun ownerPackage(record: Any): String? = runCatching {
        record.javaClass.getDeclaredField("packageName")
            .apply { isAccessible = true }.get(record) as? String
    }.recoverCatching {
        val info = record.javaClass.getDeclaredField("info")
            .apply { isAccessible = true }.get(record) as android.content.pm.ActivityInfo
        info.packageName
    }.getOrNull()
}
