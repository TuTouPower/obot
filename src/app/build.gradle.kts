import java.io.File
import java.nio.file.Files
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * t0198：单变体拍平——无 flavor 维度，资产与 JNI 放在 `src/main/assets|jniLibs`。
 * 标准任务为 `:app:assembleDebug` / `:app:packageRelease` / `:app:testDebugUnitTest` / `lintDebug`。
 */
val obotVersionName = "0.3.5"
val appProjectDir = projectDir.absolutePath

android {
    namespace = "com.obot.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.obot.app"
        minSdk = 30
        targetSdk = 35
        resourceConfigurations += listOf("zh", "zh-rCN", "en")
        versionCode = 8
        versionName = obotVersionName
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            excludes += setOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
        }
        dex.useLegacyPackaging = true
    }

    /**
     * 正式签名仅从环境变量或 `local.properties` 注入，密钥永不入库。
     * 四项缺任意一项即保持未签名 Release 产出，并打印明确的注入方式。
     */
    val localProperties = Properties().apply {
        val file = rootProject.file("local.properties")
        if (file.isFile) {
            file.inputStream().use { load(it) }
        }
    }
    fun releaseValue(envName: String, propertyName: String): String? =
        System.getenv(envName)?.trim()?.takeIf { it.isNotEmpty() }
            ?: localProperties.getProperty(propertyName)?.trim()?.takeIf { it.isNotEmpty() }

    val releaseStoreFileRaw = releaseValue("OBOT_RELEASE_STORE_FILE", "obot.release.storeFile")
    val releaseStorePassword = releaseValue("OBOT_RELEASE_STORE_PASSWORD", "obot.release.storePassword")
    val releaseKeyAlias = releaseValue("OBOT_RELEASE_KEY_ALIAS", "obot.release.keyAlias")
    val releaseKeyPassword = releaseValue("OBOT_RELEASE_KEY_PASSWORD", "obot.release.keyPassword")
    val releaseStoreFile = releaseStoreFileRaw?.let { raw ->
        val candidate = File(raw)
        if (candidate.isAbsolute) candidate else rootProject.projectDir.parentFile.resolve(raw)
    }
    val releaseSigningReady = releaseStoreFile?.isFile == true &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrBlank()

    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                logger.lifecycle(
                    "未提供 Release 签名材料：产出未签名 APK。请用环境变量 " +
                        "OBOT_RELEASE_STORE_FILE / OBOT_RELEASE_STORE_PASSWORD / " +
                        "OBOT_RELEASE_KEY_ALIAS / OBOT_RELEASE_KEY_PASSWORD，或 local.properties 的 " +
                        "obot.release.storeFile / storePassword / keyAlias / keyPassword 注入。",
                )
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // 整套单 worker 常驻多 SDK Robolectric 沙箱，默认 512 MiB 易堆溢出（t0186）。
            it.maxHeapSize = "2048m"
            it.systemProperty("obot.app.project.dir", appProjectDir)
            it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
            it.jvmArgs("-Duser.home=${System.getProperty("user.home")}", "--add-opens", "java.base/java.io=ALL-UNNAMED")
            System.getProperty("obot.screenshot.dir")?.let { dir ->
                it.systemProperty("obot.screenshot.dir", dir)
            }
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 纯 QR 解码：无 GMS、无网络、无相机框架依赖（t0145 免口令扫码配对）。
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}

// t0119: 离线 ASR tokens 与 sherpa-onnx JNI 随包内置，构建期校验资产齐备。
val asrAssetsDir = layout.projectDirectory.dir("src/main/assets/asr")
val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a")
val asrJniFiles = listOf(
    "libonnxruntime.so",
    "libsherpa-onnx-jni.so",
)
tasks.register("verifyAsrAssets") {
    doLast {
        // t0176 起模型不随包（运行时下载），构建期只校验仍内置的 tokens 与 JNI。
        val missingAssets = listOf("tokens.txt")
            .map { asrAssetsDir.file(it).asFile }
            .filterNot { it.isFile }
        val missingJni = asrJniFiles.map { jniLibsDir.file(it).asFile }.filterNot { it.isFile }
        if (missingAssets.isNotEmpty() || missingJni.isNotEmpty()) {
            throw GradleException(
                "缺少内置 tokens 资产或 JNI 库：" +
                    (missingAssets.map { it.path } + missingJni.map { it.path }).joinToString() +
                    "；请先运行 python3 scripts/fetch_asr_models.py",
            )
        }
    }
}

// t0126/t0196: 内置配套的双板型（voice_16m + generic_4m）合一固件。
val firmwareAssetScript = rootProject.projectDir.parentFile.resolve("scripts/sync_firmware_asset.py")
val firmwareDir = layout.projectDirectory.dir("src/main/assets/firmware")
fun registerFirmwareVerification(taskName: String, outputDir: org.gradle.api.file.Directory) {
    tasks.register(taskName) {
        val outputPath = outputDir.asFile.absolutePath
        doLast {
            val execution = providers.exec {
                commandLine(
                    "python3",
                    firmwareAssetScript.absolutePath,
                    "--check",
                    "--output",
                    outputPath,
                )
                isIgnoreExitValue = true
            }
            val result = execution.result.get()
            if (result.exitValue != 0) {
                val detail = execution.standardOutput.asText.get() + execution.standardError.asText.get()
                val hasFirmwareSource = rootProject.projectDir.parentFile.resolve("src/firmware").isDirectory
                val fixHint = if (hasFirmwareSource) {
                    "请先运行 ./src/firmware/build.sh 与 ./src/firmware/build.sh --generic-4m 编译双板型固件，" +
                        "再运行 python3 scripts/sync_firmware_asset.py --output $outputPath"
                } else {
                    "请先运行 python3 scripts/fetch_firmware_assets.py --output $outputPath"
                }
                throw GradleException(
                    "内置配套固件资产缺失或校验失败（$taskName），已阻断 APK 打包：\n$detail\n$fixHint",
                )
            }
        }
    }
}
registerFirmwareVerification("verifyBundledFirmware", firmwareDir)

fun registerApkArtifactsVerification(taskName: String, variant: String) =
    tasks.register(taskName) {
        doLast {
            val projectRoot = rootProject.projectDir.parentFile
            val execution = providers.exec {
                commandLine(
                    "python3",
                    projectRoot.resolve("scripts/verify_apk_flavors.py").absolutePath,
                    "--build-dir",
                    layout.buildDirectory.get().asFile.absolutePath,
                    "--variant",
                    variant,
                )
                isIgnoreExitValue = true
            }
            val result = execution.result.get()
            val detail = execution.standardOutput.asText.get() + execution.standardError.asText.get()
            if (result.exitValue != 0) {
                throw GradleException("APK 结构/体积门禁未通过（$variant）：\n$detail")
            }
            logger.lifecycle(detail.trim())
        }
    }

val verifyDebugArtifacts = registerApkArtifactsVerification(
    "verifyDebugArtifacts",
    "debug",
)

tasks.matching {
    it.name in setOf(
        "packageDebug",
        "packageRelease",
    )
}.configureEach {
    dependsOn("verifyAsrAssets", "verifyBundledFirmware")
}
tasks.matching { it.name == "packageDebug" }.configureEach {
    finalizedBy(verifyDebugArtifacts)
}

val artifactsDir = rootProject.projectDir.resolve("../artifacts")

fun removeArtifactIfExists(targetName: String) {
    Files.deleteIfExists(artifactsDir.resolve(targetName).toPath())
}

// 浅层安装包位置：assembleDebug 后把 Debug APK 复制到仓库根 artifacts/，与 Release 分名防覆盖。
val copyDebugApkToArtifacts = tasks.register<Copy>("copyDebugApkToArtifacts") {
    val targetName = "obot-v$obotVersionName-debug.apk"
    from(layout.buildDirectory.dir("outputs/apk/debug"))
    include("app-debug.apk")
    rename("app-debug.apk", "obot-v$obotVersionName-debug.apk")
    into(artifactsDir)
    doFirst { removeArtifactIfExists(targetName) }
}
tasks.matching { it.name == "assembleDebug" }.configureEach {
    finalizedBy(copyDebugApkToArtifacts)
}

val verifyReleaseArtifacts = registerApkArtifactsVerification(
    "verifyReleaseArtifacts",
    "release",
)
// 浅层安装包位置：packageRelease 后把已签名 Release APK 复制到仓库根 artifacts/。
val copyReleaseApkToArtifacts = tasks.register<Copy>("copyReleaseApkToArtifacts") {
    val targetName = "obot-v$obotVersionName.apk"
    from(layout.buildDirectory.dir("outputs/apk/release"))
    include("app-release.apk")
    rename("app-release.apk", "obot-v$obotVersionName.apk")
    into(artifactsDir)
    mustRunAfter(verifyReleaseArtifacts)
    onlyIf { verifyReleaseArtifacts.get().state.failure == null }
    doFirst { removeArtifactIfExists(targetName) }
}
tasks.matching { it.name == "packageRelease" }.configureEach {
    finalizedBy(verifyReleaseArtifacts, copyReleaseApkToArtifacts)
}

// t0176：模型不进包的强制层——合并产物中删除模型文件（fetch 落点 modelsrc 为第一层，产物门禁为第三层），
// 残留/软链进 assets 的模型文件也不能进 APK。
tasks.matching { it.name == "mergeDebugAssets" || it.name == "mergeReleaseAssets" }
    .configureEach {
        doLast {
            val variantDir = name.removePrefix("merge").removeSuffix("Assets")
                .replaceFirstChar { it.lowercase() }
            val modelFile = layout.buildDirectory
                .file("intermediates/assets/$variantDir/$name/asr/model.int8.onnx").get().asFile
            if (modelFile.exists()) {
                modelFile.delete()
            }
        }
    }
