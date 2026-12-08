import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 签名配置走仓库外的 keystore.properties（已被 .gitignore 忽略），密码不进版本库；
// 文件不存在时 release 产出未签名 APK，只影响本地发布构建，不影响 debug。
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.clipbridge.app"
    compileSdk = 36

    signingConfigs {
        if (keystoreProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "com.clipbridge.app"
        // 26 = Android 8.0。libxposed service 库要求 minSdk 26；
        // 2026 年 Android 7.x 已无实际装机，直接抬升。
        minSdk = 26
        // targetSdk 保持 34，规避 Android 15 对前台服务(dataSync)的 6 小时时长上限
        targetSdk = 34
        // versionCode 必须单调递增，否则覆盖安装会被系统拒绝。
        // 编码规则：主版本*10000 + 次版本*100 + 修订号（1.0.0 → 10000）。
        // 从 0.9.9(909) 跳到 1.0.0 用 10000 而不是 1000 —— 后者会让 1.0.0 与
        // 将来的 0.10.0 在同一区间，留出进位空间才不会撞车。
        versionCode = 10000
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            // 开启 minify 有两个原因：产物体积小是一方面，更关键的是 LSPosed
            // fork 的 daemon 对模块 dex 预载有大小上限 —— 实测 dex 总量约 19MB
            // 的模块会被静默跳过（不注入任何进程），10MB 以内的正常加载。
            // 混淆后 dex 降到 ~10MB 以内，绕开该限制。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystoreProps.getProperty("storeFile") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // ---- AndroidX 基础 ----
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")

    // ---- Compose UI ----
    implementation(platform("androidx.compose:compose-bom:2024.10.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")

    // ---- 网络（JSON 用 Android 内置 org.json，不引入额外序列化库）----
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // ---- LSPosed 模块（libxposed API 102）----
    // compileOnly：运行时由 LSPosed 框架提供该类，不能打进 APK，
    // 否则在没装 LSPosed 的机器上会因类冲突导致模块加载失败。
    compileOnly("io.github.libxposed:api:102.0.0")
    // service 库：framework 托管的 IPC 通道（remote preferences），
    // Hook（system_server）与 App 两端都用它收发剪贴板事件。
    implementation("io.github.libxposed:service:101.0.0") {
        // 该库的 POM 传递依赖 kotlin-stdlib 2.2，与项目 Kotlin 2.0.21 编译器冲突；
        // 运行时用项目自带的 stdlib 即可。
        exclude(group = "org.jetbrains.kotlin")
    }
}
