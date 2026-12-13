import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val abis = providers.gradleProperty("mff.abis").orNull?.split(",") ?: listOf("arm64-v8a", "x86_64")

// リリース署名: リポジトリ直下の keystore.properties (git には入れない) か、環境変数 MFF_* から読む。
// どちらも無ければ未署名の APK を出す。鍵とパスワードはリポジトリの外に置く。
//   storeFile=~/.android/keystores/material-ffmpeg-release.jks             (MFF_KEYSTORE_FILE。~ は家ディレクトリ)
//   storePasswordFile=~/.android/keystores/material-ffmpeg-release.password (MFF_KEYSTORE_PASSWORD_FILE)
//     またはパスワードそのもの storePassword=…                             (MFF_KEYSTORE_PASSWORD)
//   keyAlias=material-ffmpeg     (MFF_KEY_ALIAS。省略時は material-ffmpeg)
//   keyPassword=…                (MFF_KEY_PASSWORD。省略時はストアのパスワードと同じ)
val keystoreProps = Properties().apply {
    providers.fileContents(rootProject.layout.projectDirectory.file("keystore.properties")).asText.orNull
        ?.let { load(it.reader()) }
}
fun signingValue(key: String, env: String): String? =
    keystoreProps.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() } ?: providers.environmentVariable(env).orNull
fun signingPath(key: String, env: String): File? =
    signingValue(key, env)?.replaceFirst(Regex("^~(?=/|$)"), System.getProperty("user.home"))?.let { rootProject.file(it) }
val releaseStoreFile = signingPath("storeFile", "MFF_KEYSTORE_FILE")
val releaseStorePassword = signingValue("storePassword", "MFF_KEYSTORE_PASSWORD")
    ?: signingPath("storePasswordFile", "MFF_KEYSTORE_PASSWORD_FILE")?.let { f ->
        providers.fileContents(rootProject.layout.projectDirectory.file(f.absolutePath)).asText.orNull?.trim()
            ?: error("storePasswordFile が読めません: $f")
    }

android {
    namespace = "dev.materialffmpeg.app"
    ndkVersion = libs.versions.ndk.get()
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "dev.materialffmpeg"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += abis }
    }

    // ABI 別の APK (app-<abi>-release.apk) と、全 ABI 入りの universal APK を出す
    splits {
        abi {
            isEnable = true
            reset()
            include(*abis.toTypedArray())
            isUniversalApk = abis.size > 1
        }
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = signingValue("keyAlias", "MFF_KEY_ALIAS") ?: "material-ffmpeg"
                keyPassword = signingValue("keyPassword", "MFF_KEY_PASSWORD") ?: releaseStorePassword
                // v3 は将来の鍵ローテーションのため (minSdk 29 なので v1 は不要)
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// リポジトリ直下の THIRD_PARTY_NOTICES.txt をアプリの assets に入れる (ライセンス画面で表示する)
abstract class CopyNotices : DefaultTask() {
    @get:InputFile abstract val notices: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun copy() {
        val dir = output.get().asFile
        dir.deleteRecursively()
        dir.mkdirs()
        notices.get().asFile.copyTo(dir.resolve(notices.get().asFile.name))
    }
}
val copyNotices = tasks.register<CopyNotices>("copyNotices") {
    notices = rootProject.layout.projectDirectory.file("THIRD_PARTY_NOTICES.txt")
}
androidComponents {
    onVariants { variant -> variant.sources.assets?.addGeneratedSourceDirectory(copyNotices, CopyNotices::output) }
}

dependencies {
    implementation(project(":core:engine"))
    implementation(project(":core:command"))
    implementation(project(":core:preset"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
