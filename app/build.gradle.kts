import java.io.File
import java.util.Properties

// 版本号单一来源（P0-3）：只改仓库根 version.properties，再跑
// python3 tools/sync_version.py 同步 AppVersion.kt。禁止在此写死版本号。
val versionProps = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}

// 正式签名（可选，批次A）：仓库根 keystore.properties 存在才启用
// release 签名；不存在不报错，assembleRelease 产出未签名包
// （app-release-unsigned.apk，仅供 R8/体积验证，不能直接安装交付）。
// 模板见仓库根 keystore.properties.example，复制为 keystore.properties
// 后填本机路径/口令；该文件已在 .gitignore，永不入仓，口令不写死在
// 构建脚本。文件存在但缺键/路径不存在则直接报错，避免误以为已签名。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}
// CI 签名：环境变量优先（GitHub Secrets 注入，密钥不入仓）；
// 本地仍可用 keystore.properties。二者皆无则未签名不报错。
val envStoreFile = System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val envStorePassword = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
val envKeyAlias = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() }
val envKeyPassword = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val hasEnvSigning = listOf(envStoreFile, envStorePassword, envKeyAlias, envKeyPassword)
    .all { it != null }
val hasReleaseSigning = hasEnvSigning || keystorePropsFile.exists()
if (hasEnvSigning) {
    require(File(envStoreFile!!).exists()) {
        "KEYSTORE_PATH 指向的文件不存在"
    }
} else if (keystorePropsFile.exists()) {
    val missing = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
        .filter { keystoreProps.getProperty(it).isNullOrBlank() }
    require(missing.isEmpty()) {
        "keystore.properties 缺少必填项: ${missing.joinToString()}（模板见 keystore.properties.example）"
    }
    require(rootProject.file(keystoreProps.getProperty("storeFile").trim()).exists()) {
        "keystore.properties 的 storeFile 指向的文件不存在: " +
            keystoreProps.getProperty("storeFile")
    }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.yueying.player"
    // 批次B：compileSdk/targetSdk 35 -> 36（Android 16）。
    // AGP 8.13.2 最高支持 API 36.1，默认 build-tools 仍 35.0.0，
    // CI 只需把 sdkmanager 平台行换成 platforms;android-36。
    // target 36 行为变更核查：edge-to-edge opt-out 在 Android 16
    // 上失效（本仓已 enableEdgeToEdge + insets 适配，无 opt-out）；
    // 预测性返回默认开启且 onBackPressed/KEYCODE_BACK 不再派发
    // （本仓全用 Compose BackHandler，无旧式覆写）；>=600dp 大屏
    // 忽略方向/可调整约束（manifest 未锁方向）。真机仍需在
    // Android 16 上回归返回手势动画与大屏/折叠屏布局。
    compileSdk = 37
    compileSdkMinor = 1
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "com.yueying.player"
        minSdk = 26
        targetSdk = 36
        versionCode = versionProps.getProperty("versionCode").trim().toInt()
        versionName = versionProps.getProperty("versionName").trim()
    }
    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                if (hasEnvSigning) {
                    storeFile = File(envStoreFile!!)
                    storePassword = envStorePassword
                    keyAlias = envKeyAlias
                    keyPassword = envKeyPassword
                } else {
                    storeFile = rootProject.file(
                        keystoreProps.getProperty("storeFile").trim())
                    storePassword = keystoreProps.getProperty("storePassword")
                    keyAlias = keystoreProps.getProperty("keyAlias").trim()
                    keyPassword = keystoreProps.getProperty("keyPassword")
                }
            }
        }
    }
    buildTypes {
        release {
            // R8（批次A）：混淆+压缩+资源收缩。保守 keep 规则见
            // app/proguard-rules.pro（每条注明理由）；mapping 文件在
            // app/build/outputs/mapping/release/，崩溃栈还原靠它，
            // 发版时与 APK 一起归档（不入仓）。
            // 注意：手动流水线 build_manual.py 不走 R8（复用 debug
            // 底包换 dex），本开关只影响 Gradle release 构建。
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 无 keystore.properties 时不设签名（产出 unsigned 包，
            // 不报错）；有则用正式签名。debug 构建不受影响。
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true }
    // Lint（P1-16）：CI 跑 lintDebug；存量警告先不阻断构建（abortOnError=false），
    // 新代码仍应在报告里清零自己引入的问题。基线文件待首次 CI 报告后按需生成。
    lint {
        abortOnError = false
        checkReleaseBuilds = false
        warningsAsErrors = false
    }
    testOptions {
        // 单测为纯 JVM 逻辑（解析/缓存/契约），不依赖 Android 运行时；
        // android.jar 桩方法返回默认值，避免误触时整套测试崩掉。
        unitTests.isReturnDefaultValues = true
    }
}

// Kotlin 2.3 已移除旧 kotlinOptions { jvmTarget = "17" } 写法，
// 改用 compilerOptions DSL，并保持与 compileOptions 的 Java 17 一致。
kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    // Baseline Profile 安装器（批次A）：把 app/src/main/baseline-prof.txt
    // 编译进包并在首启安装为 ART profile，冷启动/首屏少走 JIT。
    // 1.3.1 原已是传递依赖（deps-allowlist 已含此构件），显式声明
    // 不新增手动流水线打包面。生成/更新路径见 docs/PERF_BASELINE.md。
    implementation(libs.androidx.profileinstaller)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    // material-icons-core 在用：YueIcons 复用 17 个 Icons.Filled 核心图标
    // （S 批核查：评审误判为悬空，实际删除会编译失败，保留）
    implementation(libs.compose.material.icons.core)
    // ui-tooling-preview 只供 @Preview 调试（S 批）：debugImplementation，
    // 不进正式包；当前无 @Preview 用法，保留声明方便后续加预览
    debugImplementation(libs.compose.ui.tooling.preview)
    // Navigation Compose 已移除（P2-24）；lifecycle-viewmodel-compose
    // 已移除（S 批）：全仓零 ViewModel 使用，悬空依赖不进包
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.datasource) // SimpleCache 分片缓存（P0-6）
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash) // DASH（P2-18，批次B启用），离线面见 libs.versions.toml
    implementation(libs.media3.ui)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp) // Coil3 网络 fetcher（批次E，缺了网络图静默失败）
    implementation(libs.jsoup)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}

ksp {
    arg("room.generateKotlin", "true")
    // schema 导出入仓（M 批 #20）：迁移测试/审查以 app/schemas 为准
    arg("room.schemaLocation", "$projectDir/schemas")
}
