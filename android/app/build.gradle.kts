import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
}

// release 的签名材料放在仓库根目录的 keystore.properties 里（已被 .gitignore 忽略）。
// 文件不存在时 release 保持未签名——assembleDebug 与所有测试都不受影响；
// 但**真正要出包**时（assembleRelease / bundleRelease / packageRelease）直接失败，
// 见文件末尾的 taskGraph 检查：静默产出未签名包，装到手机上才报「无证书」，
// 排查成本远高于构建时停一下。
// 注意必须 import java.util.Properties：脚本里裸写 java.util.Properties 会把 `java`
// 解析成 Gradle 的 java 扩展，而不是包名。
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "xyz.mlxkj.cradwallet"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "xyz.mlxkj.cradwallet"
        minSdk = 36
        targetSdk = 37
        // 版本号只有一处来源：这里（Android）与 `pc/cardwallet_pc/__init__.py`（PC），
        // 两端的 `__version__` / `versionName` 必须同号，发布说明由 versionName 派生。
        //
        // versionCode 与 versionName 分开管理：versionCode 只准往上走，覆盖安装要求它
        // 严格大于手机上已装的那个数字；为了「好看」把它重置回 1，系统会直接拒绝安装。
        versionCode = 71
        versionName = "1.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    // 模拟器是 x86_64。ML Kit 的原生 OCR 库每个 ABI 约 10MB，四个全打会让 APK 直接翻倍，
    // 而真机只需要 arm 两种。需要出一个「能在模拟器上跑的 release 包」做验证时，
    // 临时加 -PincludeX86 带上 x86 即可，不必改配置。
    val includeX86Abis = providers.gradleProperty("includeX86").isPresent

    buildTypes {
        debug {
            // debug 包保留全部 ABI：模拟器与真机都能直接装
            ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86") }
        }
        release {
            ndk {
                abiFilters += if (includeX86Abis) {
                    setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
                } else {
                    // arm64 覆盖现代手机，armeabi-v7a 兜底老机器
                    setOf("arm64-v8a", "armeabi-v7a")
                }
            }
            optimization {
                enable = false
            }
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
    }
    buildFeatures {
        compose = true
        // AGP 8+ 默认不再生成 BuildConfig。这里打开是为了让 User-Agent 能从
        // versionName 派生——UA 被写死过一次，结果 3.2.2 的同步请求带着上一版的
        // UA 出去，被数据源前面的网关区别对待，症状还伪装成「凭据无效」。
        buildConfig = true
    }
}

dependencies {
    // Compose BOM (manages Compose library versions)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)

    // Core & Lifecycle
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // Room (SQLite + Persistence Layer)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Hilt (Dependency Injection)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)

    // Coil (Image Loading)
    implementation(libs.coil.compose)
    implementation(libs.coil.svg)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // 银行与云闪付截图识别（沿用一套捆绑中文模型，离线可用并控制包体）
    implementation(libs.mlkit.text.recognition.chinese)
    // WebDAV 需要 PROPFIND/MKCOL/MOVE 等标准 HttpURLConnection 不支持的扩展方法
    implementation(libs.okhttp)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

// 3.1 起取消原 120 MB 目标，但正式 APK 不得超过 512 MiB。
val verifyReleasePackageSize by tasks.registering {
    group = "verification"
    description = "Fails when the release APK exceeds the 512 MiB hard limit."
    inputs.file(layout.buildDirectory.file("outputs/apk/release/app-release.apk"))
    doLast {
        val apk = inputs.files.singleFile
        check(apk.exists()) { "Release APK does not exist: ${apk.absolutePath}" }
        val limit = 512L * 1024L * 1024L
        check(apk.length() <= limit) {
            "Release APK is ${apk.length()} bytes; hard limit is $limit bytes (512 MiB)."
        }
    }
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy(verifyReleasePackageSize)
}

/**
 * 出 release 包却没有签名材料时，**直接失败**。
 *
 * `signingConfigs { if (exists) ... }` 这种写法在缺文件时会安静地跳过签名，
 * 于是构建「成功」、产物是一个未签名 APK——装到手机上才报「未安装/无证书」，
 * 而 CI 里那一步看起来是绿的。这种情况发生在每一次新克隆的仓库上。
 *
 * 只拦真正要出包的任务：`assembleDebug`、单测、lint 全都不受影响。
 */
gradle.taskGraph.whenReady {
    val packaging = allTasks.any { task ->
        task.project == project && (
            task.name == "assembleRelease" ||
                task.name == "bundleRelease" ||
                task.name == "packageRelease"
            )
    }
    if (packaging && !keystorePropertiesFile.exists()) {
        throw GradleException(
            "缺少 release 签名材料：${keystorePropertiesFile.absolutePath}\n" +
                "请建 ${keystorePropertiesFile.name}（已被 .gitignore 忽略），内容四行：\n" +
                "  storeFile=keystore/cardwallet-release.jks\n" +
                "  storePassword=<口令>\n" +
                "  keyAlias=<别名>\n" +
                "  keyPassword=<口令>\n" +
                "已有发布版的私钥必须保住：换一把钥匙意味着老用户只能卸载重装。"
        )
    }
}
