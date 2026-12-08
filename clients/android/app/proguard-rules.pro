# LSPosed 模块必需的 keep 规则。
#
# 1. Hook 入口类：META-INF/xposed/java_init.list 按类名字符串反射实例化，
#    R8 看不到这层引用，必须显式保留。
# 2. libxposed service 库：framework 通过 AndroidManifest 注册的
#    XposedProvider（由 AAR 清单合并，AGP 会自动 keep manifest 组件）与
#    Binder Stub 的反射路径进入，整包保留最稳妥。
-keep class com.clipbridge.app.xposed.** { *; }
-keep class io.github.libxposed.service.** { *; }
-keep class io.github.libxposed.api.** { *; }

# OkHttp / Conscrypt 反射相关的通用规则（AGP 默认规则未覆盖的部分）
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
