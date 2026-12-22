import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val abis = providers.gradleProperty("mff.abis").orNull?.split(",") ?: listOf("arm64-v8a", "x86_64")

// Release signing: read from keystore.properties in the repository root (never committed) or from MFF_*
// environment variables. Without either, the APKs are left unsigned. Keep the key and password outside the repository.
//   storeFile=~/.android/keystores/material-ffmpeg-release.jks             (MFF_KEYSTORE_FILE; ~ is the home directory)
//   storePasswordFile=~/.android/keystores/material-ffmpeg-release.password (MFF_KEYSTORE_PASSWORD_FILE)
//     or the password itself: storePassword=…                             (MFF_KEYSTORE_PASSWORD)
//   keyAlias=material-ffmpeg     (MFF_KEY_ALIAS; defaults to material-ffmpeg)
//   keyPassword=…                (MFF_KEY_PASSWORD; defaults to the store password)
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
            ?: error("Cannot read storePasswordFile: $f")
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
        versionCode = 4
        versionName = "0.2.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The splits below do not limit the universal APK, so without this it also gets the 32-bit libraries of
        // AndroidX and installs on devices the engine does not support. With a single ABI there is no universal
        // APK, and AGP rejects abiFilters together with splits
        if (abis.size > 1) ndk { abiFilters += abis }
    }

    // Per-ABI APKs (app-<abi>-release.apk) plus a universal APK with every ABI
    splits {
        abi {
            isEnable = true
            reset()
            include(*abis.toTypedArray())
            isUniversalApk = abis.size > 1
        }
    }

    // Compressed in the APK and extracted at installation. That takes about 30 MB more on the device, but halves the
    // download, which GitHub serves in full for every update (Play would compress it by itself)
    packaging { jniLibs { useLegacyPackaging = true } }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = signingValue("keyAlias", "MFF_KEY_ALIAS") ?: "material-ffmpeg"
                keyPassword = signingValue("keyPassword", "MFF_KEY_PASSWORD") ?: releaseStorePassword
                // v3 allows key rotation later (v1 is not needed with minSdk 29)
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

    // The UI is translated into English (default) and Japanese only. Dropping the other languages of the
    // libraries keeps system-provided strings consistent, and the generated locale config enables the
    // per-app language setting on Android 13+ (the default locale is in res/resources.properties)
    androidResources {
        localeFilters += listOf("en", "ja")
        generateLocaleConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Put THIRD_PARTY_NOTICES.txt from the repository root into the app assets (shown on the licenses screen)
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
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
