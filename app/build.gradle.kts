plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.qtwl.gateway"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.qtwl.gateway"
        minSdk = 24
        targetSdk = 36
    versionCode = 235
        versionName = "3.18.46"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // 只保留 arm64：llama.cpp 等 .so 需要
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    // ★★ 双轨包名：正式版 formal（com.qtwl.gateway）/ 测试版 cs（com.qtwl.gateway.cs），同一 qitong.jks 签名可共存 ★★
    flavorDimensions += "track"
    productFlavors {
        create("formal") {
            dimension = "track"
            applicationId = "com.qtwl.gateway"
            versionName = "3.18.46"
        }
        create("cs") {
            dimension = "track"
            applicationId = "com.qtwl.gateway.cs"
            versionName = "3.18.46-32"
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    // ★★★ AGP 9.0.0 aarch64 资源优化器空输出补丁 ★★★
    //
    //  症状：assembleFormalRelease 报 BUILD SUCCESSFUL，但产出的 APK 里
    //        没有 AndroidManifest.xml、没有 resources.arsc、没有 res/，
    //        整个包只有 classes*.dex + lib/*.so（48.9MB，比正常包小 12MB），
    //        装到设备上直接是「解析包错误」。
    //
    //  根因：AGP 9 新增的 optimizeXxxResources 任务（依赖 aapt2 optimize）
    //        在 linux-aarch64 上跑完只写了 output-metadata.json，
    //        metadata 里声明的 resources-formal-release-optimize.ap_ 根本不存在。
    //        package 阶段读到空目录 → 资源全丢，且不报错。
    //
    //  修法见 app/build.gradle.kts 末尾的 afterEvaluate 块（禁用该任务）。

    val releaseKeystore = file("qitong.jks")
    val releaseStorePassword = providers.gradleProperty("QITONG_STORE_PASSWORD")
        .orElse(providers.environmentVariable("QITONG_STORE_PASSWORD"))
    val releaseKeyAlias = providers.gradleProperty("QITONG_KEY_ALIAS")
        .orElse(providers.environmentVariable("QITONG_KEY_ALIAS"))
    val releaseKeyPassword = providers.gradleProperty("QITONG_KEY_PASSWORD")
        .orElse(providers.environmentVariable("QITONG_KEY_PASSWORD"))

    signingConfigs {
        if (releaseKeystore.exists() && releaseStorePassword.isPresent && releaseKeyAlias.isPresent && releaseKeyPassword.isPresent) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = releaseStorePassword.get()
                keyAlias = releaseKeyAlias.get()
                keyPassword = releaseKeyPassword.get()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        debug {
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // ★★★ 安卓 7/API 24+ 兼容：java.time/stream 等 Java 8+ API 自动脱糖，
        //     否则老系统运行到这些 API 直接 NoSuchMethodError 崩 ★★★
        isCoreLibraryDesugaringEnabled = true
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // llama.cpp 运行时以 lib*.so 形式打包，关闭压缩以便安装时解压到 nativeLibraryDir
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

// Force ARM64 AAPT2 only on Linux/aarch64 (for on-device/Termux builds).
// Desktop Windows/macOS/Linux builds must use Gradle's native host artifact.
val isLinuxArm64Host = System.getProperty("os.name").contains("linux", ignoreCase = true) &&
    System.getProperty("os.arch").lowercase() in setOf("aarch64", "arm64")
if (isLinuxArm64Host) {
    configurations.all {
        resolutionStrategy.eachDependency {
            if (requested.group == "com.android.tools.build" && requested.name == "aapt2") {
                useTarget("com.android.tools.build:aapt2:${requested.version}:linux-aarch64")
            }
        }
    }
}

// ★★★ AGP 9.0.0 在 linux-aarch64 上的资源优化空输出 —— 已在 gradle.properties 修复 ★★★
//
//  症状：optimizeXxxResources（aapt2 optimize）在这台机器上跑完只写
//        output-metadata.json，声明的 resources-*-optimize.ap_ 不产出，
//        package 阶段于是静默丢掉 AndroidManifest.xml / resources.arsc / res/，
//        打出的 APK 只有 dex + so（48.9MB），装不上（解析包错误）。
//
//  修法：gradle.properties 里加
//        android.enableResourceOptimizations=false
//        直接跳过这条 optimize 链路，processResources 的产物原样进 package。
//        （已实测：修复后 APK 从 142 项 → 500 项，manifest/arsc 齐全）

dependencies {
    // Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)

    // Ktor Server
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.websockets)

    // Room Database
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // OkHttp
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.okhttp.logging)

    // Kotlinx Serialization
    implementation(libs.kotlinx.serialization.json)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // WorkManager (定时备份)
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // ★★★ Core Library Desugaring 运行时（配合 isCoreLibraryDesugaringEnabled）★★★
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    // Shizuku（本地模型保活 + 后台命令）
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    // SSH 隧道（公网映射）
    implementation("com.github.mwiede:jsch:0.2.20")
    // Miuix（HyperOS 组件色板）
    implementation(libs.miuix)
    // LiquidGlass 玻璃拟态（kyant）
    implementation(libs.kyant.backdrop)
    implementation(libs.kyant.capsule)
    implementation(libs.kyant.shapes)

    // Test
    testImplementation(libs.junit)
    testImplementation("org.mockito:mockito-core:5.14.2")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
