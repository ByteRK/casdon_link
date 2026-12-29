import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
    // AGP 9 起 Kotlin 编译由 AGP 内置（built-in Kotlin）提供，不再需要 kotlin-android 插件。
    alias(libs.plugins.android.application)
}

// APK 产物时间戳与页脚展示的编译时间取同一次构建时刻，避免两者出现秒级偏差。
val buildMoment = Date()
val apkTimestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(buildMoment)
val buildTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(buildMoment)

// 版本号规范（见 docs/TECHNICAL_DESIGN.md 第 11 节）：MAJOR.MINOR.PATCH，每次改动必须递增其一。
//   MAJOR 不兼容变更 / MINOR 新增功能 / PATCH 修复、样式与重构；一批改动按其中最高级别递增。
val appMajor = 3
val appMinor = 6
val appPatch = 5
val appVersionName = "$appMajor.$appMinor.$appPatch"
// versionCode 由版本名派生，避免两者不同步：MAJOR*10000 + MINOR*100 + PATCH。
val appVersionCode = appMajor * 10000 + appMinor * 100 + appPatch

// 仅 debug 构建可指向本地授权平台联调；release 始终使用代码内混淆后的生产地址。
val authBaseUrlOverride = (project.findProperty("authBaseUrl") as String?).orEmpty()
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

// 仅 debug 构建可覆盖机型规则云端地址；release 始终使用代码内混淆后的生产地址。
val profileBaseUrlOverride = (project.findProperty("profileBaseUrl") as String?).orEmpty()
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

// Android release 签名：本地从仓库根目录 keystore.properties 读取（已忽略），
// CI 从 ANDROID_KEYSTORE_PATH / ANDROID_KEYSTORE_PASSWORD / ANDROID_KEY_ALIAS / ANDROID_KEY_PASSWORD 读取。
val signingProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

fun signingSetting(name: String, env: String): String? =
    signingProperties.getProperty(name)?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv(env)?.trim()?.takeIf { it.isNotEmpty() }

val releaseStorePath = signingSetting("storeFile", "ANDROID_KEYSTORE_PATH")
val releaseStorePassword = signingSetting("storePassword", "ANDROID_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingSetting("keyAlias", "ANDROID_KEY_ALIAS")
val releaseKeyPassword = signingSetting("keyPassword", "ANDROID_KEY_PASSWORD")
val hasReleaseSigning = listOf(
    releaseStorePath,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }
if (hasReleaseSigning && !rootProject.file(releaseStorePath!!).isFile) {
    throw GradleException("找不到 release 签名文件：$releaseStorePath")
}

// 统一签名密钥目录：公私钥都在仓库根目录 keys/；私钥由 .gitignore 忽略。
// 构建时只把公钥同步进生成的 assets 目录，避免把私钥打进 APK。
val signingPublicKey = rootProject.layout.projectDirectory.file("keys/package-signing-public.pem")
val generatedSigningAssetsDir = layout.buildDirectory.dir("generated/signingAssets")
abstract class SyncSigningPublicKey : DefaultTask() {
    @get:InputFile
    abstract val publicKey: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun sync() {
        val source = publicKey.get().asFile
        require(source.isFile) { "缺少统一签名公钥：${source.absolutePath}" }
        val destination = outputDir.get().asFile
        if (destination.exists()) destination.deleteRecursively()
        destination.mkdirs()
        source.copyTo(File(destination, source.name), overwrite = true)
    }
}

val syncSigningPublicKey = tasks.register<SyncSigningPublicKey>("syncSigningPublicKey") {
    publicKey.set(signingPublicKey)
    outputDir.set(generatedSigningAssetsDir)
}

android {
    namespace = "com.example.casdonlink"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "com.example.casdonlink"
        minSdk = 24
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        // 编译时间注入 BuildConfig，供首页底部「版本与版权」声明展示。
        buildConfigField("String", "BUILD_TIME", "\"$buildTime\"")
        // 授权服务本地联调地址；默认空串，release 不会使用它。
        buildConfigField("String", "AUTH_BASE_URL_OVERRIDE", "\"$authBaseUrlOverride\"")
        // 机型规则云端联调地址；默认空串，release 不会使用它。
        buildConfigField("String", "PROFILE_BASE_URL_OVERRIDE", "\"$profileBaseUrlOverride\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseStorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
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
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        // 首页页脚的版本/编译时间来自 BuildConfig，必须显式开启（AGP 8+ 默认关闭）。
        buildConfig = true
    }
}

// 统一 APK 产物命名：CasdonLink_<debug|release>_V<版本名>_<时间戳>.apk
// AGP 9 移除了旧版 applicationVariants 变体 API，改用 androidComponents 的 VariantOutput.outputFileName。
androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            syncSigningPublicKey,
            SyncSigningPublicKey::outputDir
        )
        variant.outputs.forEach { output ->
            output.outputFileName.set(
                "CasdonLink_${variant.buildType}_V${appVersionName}_${apkTimestamp}.apk"
            )
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation(libs.junit)
    // JVM 单元测试使用真实 org.json 实现（android.jar 中只有抛异常的桩）。
    testImplementation("org.json:json:20240303")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
