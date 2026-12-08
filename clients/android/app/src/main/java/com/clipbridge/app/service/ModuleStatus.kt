package com.clipbridge.app.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.clipbridge.app.data.Prefs
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LSPosed 模块的**激活检测**。
 *
 * ## 两个独立信号，缺一不可
 *
 * 只靠一种信号会误判，所以这里同时看两条：
 *
 * 1. **框架服务是否连上**（`XposedServiceHelper`）
 *    这是 libxposed 官方给的激活判定，现成实现见 `parallelcc/MiCTS`、
 *    `com.hazbu.xpoint`、`com.hazbu.xcam` —— 都是在 App 里注册
 *    `OnServiceListener`，`onServiceBind` 拿到非空的 `XposedService` 即算激活。
 *    注意 API 102 起框架**不再把模块注入模块自身的进程**，所以"hook 自己的
 *    isModuleActive 返回 true"那套老办法已经失效，必须改用这个。
 *
 * 2. **system_server 里的 Hook 是否真的装上了**（开机信标）
 *    服务连上只证明"LSPosed 认得这个模块"，并不证明它真的被注入到
 *    system_server —— 作用域没勾「系统框架」时就是这样：服务能连，
 *    但剪贴板放行永远不生效。所以 Hook 侧每次注入成功都会通过
 *    `startService` 的 Intent 带一个信标过来（见 ClipBridgeXposedModule）。
 *
 * 判定表：
 *
 * | 框架服务 | 本次开机有信标 | 结论 |
 * | --- | --- | --- |
 * | 连上 | 有 | 真正生效 |
 * | 连上 | 无 | 模块被认，但没注入进 system_server（作用域问题） |
 * | 未连 | 有 | Hook 在跑，但框架服务通道没通（重装/守护进程重启中） |
 * | 未连 | 无 | 完全没生效 |
 *
 * ## 为什么信标要落盘
 *
 * 信标通常在开机时到达，那时界面还没起来。只放内存的话用户打开设置页时
 * 就丢了，永远显示"未激活"。所以落盘到 Prefs，并结合开机时刻判断
 * "是不是本次开机写的"——上一次开机的残留信标不算激活。
 */
object ModuleStatus {

    private const val TAG = "ClipBridgeModule"

    /** 服务绑定等待窗口：超过这个时间还没连上就判定为未激活 */
    private const val BIND_TIMEOUT_MS = 3_000L

    /**
     * 信标与本机开机时刻的容差。
     *
     * system_server 注入早于 App 启动，所以 `ts` 一定 ≥ 开机时刻；
     * 留 60 秒容差吸收时钟抖动与"开机后很快注入"的先后差。
     */
    private const val BOOT_TOLERANCE_MS = 60_000L

    enum class Phase {
        /** 还没拿到结论（刚启动，等绑定结果） */
        QUERYING,

        /** 连不上框架服务：LSPosed 没装、或模块没在管理器里启用 */
        NOT_ACTIVE,

        /** 已连上框架服务：LSPosed 认可这个模块 */
        ACTIVE,
    }

    /** 一次注入留下的信标 */
    data class Beacon(val ts: Long, val hooks: Int, val api: Int) {
        /** 是否为**本次开机**写入（上次开机的残留不算） */
        fun isCurrentBoot(): Boolean {
            if (ts <= 0L) return false
            val bootWallClock = System.currentTimeMillis() - SystemClock.elapsedRealtime()
            return ts >= bootWallClock - BOOT_TOLERANCE_MS
        }
    }

    data class Snapshot(
        val phase: Phase = Phase.QUERYING,
        val framework: String = "",
        val frameworkVersion: String = "",
        val apiVersion: Int = 0,
        val scope: List<String> = emptyList(),
        val beacon: Beacon? = null,
        val error: String = "",
    ) {
        /** 作用域里是否勾了「系统框架」（API 100 之后框架给的名字是 `system`） */
        val systemScoped: Boolean
            get() = scope.any { it == "system" || it == "android" }

        /** 本次开机 Hook 真的装上了 —— 这是"确实生效"的硬证据 */
        val hookAlive: Boolean
            get() = beacon?.isCurrentBoot() == true

        /** 三条链路都通 */
        val fullyActive: Boolean
            get() = phase == Phase.ACTIVE && hookAlive
    }

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    private val _service = MutableStateFlow<XposedService?>(null)
    val service: StateFlow<XposedService?> = _service.asStateFlow()

    private val started = AtomicBoolean(false)

    /**
     * 进程级初始化，幂等。
     *
     * **必须在 Application.onCreate 里调用一次**，且全进程只能有一处注册监听：
     * `XposedServiceHelper` 内部只有一个 `mListener` 字段（不是列表），
     * 第二次 `registerListener` 会直接覆盖第一次，导致先注册的那一方永远收不到
     * `onServiceBind`。所以 HookIpc 不自己注册，由这里统一分发。
     */
    fun init(ctx: Context) {
        val app = ctx.applicationContext
        if (!started.compareAndSet(false, true)) return

        // 先把上一次落盘的信标读进来，界面立刻有内容可显示
        _state.value = _state.value.copy(beacon = readBeacon(app))

        runCatching {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    onBound(app, service)
                }

                override fun onServiceDied(service: XposedService) {
                    Log.w(TAG, "框架服务已断开")
                    _service.value = null
                    _state.value = _state.value.copy(
                        phase = Phase.NOT_ACTIVE,
                        error = "框架服务已断开（LSPosed 被停用或守护进程重启中）",
                    )
                }
            })
        }.onFailure {
            Log.w(TAG, "libxposed service 不可用", it)
            _state.value = _state.value.copy(
                phase = Phase.NOT_ACTIVE,
                error = "libxposed service 不可用：${it.message}",
            )
        }

        // 绑定是异步的，给一个等待窗口。超时还没结果就明确判定未激活，
        // 否则界面会一直停在"正在检测"，用户没法判断到底哪里没弄对。
        Handler(Looper.getMainLooper()).postDelayed({
            if (_state.value.phase == Phase.QUERYING) {
                _state.value = _state.value.copy(
                    phase = Phase.NOT_ACTIVE,
                    error = "未连上 LSPosed 框架服务",
                )
            }
        }, BIND_TIMEOUT_MS)
    }

    /** 手动刷新：重读落盘的信标 */
    fun refresh(ctx: Context) {
        _state.value = _state.value.copy(beacon = readBeacon(ctx.applicationContext))
    }

    /**
     * 处理 Hook 通过 `startService` 送来的信标。
     *
     * 这条路径不依赖框架服务通道，所以**即使 `XposedServiceHelper` 没连上，
     * 只要收到信标就能确认 Hook 已经注入 system_server**。
     */
    fun onBeacon(ctx: Context, rawJson: String?) {
        val beacon = parseBeacon(rawJson) ?: return
        val app = ctx.applicationContext
        Prefs.setHookBoot(app, beacon.ts, beacon.hooks, beacon.api)
        _state.value = _state.value.copy(beacon = beacon)
        Log.i(TAG, "收到 Hook 开机信标：hooks=${beacon.hooks} api=${beacon.api}")
    }

    // ---------- 内部 ----------

    private fun onBound(app: Context, service: XposedService) {
        _service.value = service

        // 这些 getter 都是跨进程调用，框架服务刚死时会抛 ServiceException，
        // 所以每一项都单独兜住，不能让一个失败把整个快照打掉。
        val framework = runCatching { service.frameworkName }.getOrDefault("")
        val version = runCatching { service.frameworkVersion }.getOrDefault("")
        val api = runCatching { service.apiVersion }.getOrDefault(0)
        val scope = runCatching { service.scope }.getOrNull().orEmpty()

        _state.value = Snapshot(
            phase = Phase.ACTIVE,
            framework = framework,
            frameworkVersion = version,
            apiVersion = api,
            scope = scope,
            beacon = readBeacon(app),
        )
        Log.i(TAG, "已激活：$framework $version api=$api scope=$scope")
    }

    private fun readBeacon(ctx: Context): Beacon? {
        val ts = Prefs.hookBootTs(ctx)
        if (ts <= 0L) return null
        return Beacon(ts, Prefs.hookBootHooks(ctx), Prefs.hookBootApi(ctx))
    }

    private fun parseBeacon(raw: String?): Beacon? {
        if (raw.isNullOrEmpty()) return null
        return runCatching {
            val o = JSONObject(raw)
            val ts = o.optLong("ts")
            if (ts <= 0L) null else Beacon(ts, o.optInt("hooks"), o.optInt("api"))
        }.getOrNull()
    }
}
