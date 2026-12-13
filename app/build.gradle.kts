import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val abis = providers.gradleProperty("mff.abis").orNull?.split(",") ?: listOf("arm64-v8a", "x86_64")

// リリース署名: リポジトリ直下の keystore.properties (git には入れない) か、環境変数 MFF_* から読む。
// どちらも無ければ未署名の APK を出す (署名は配布する人が行う)。
//   storeFile=/path/to/release.jks   (MFF_KEYSTORE_FILE)
//   storePassword=…                   (MFF_KEYSTORE_PASSWORD)
//   keyAlias=…                        (MFF_KEY_ALIAS)
//   keyPassword=…                     (MFF_KEY_PASSWORD)
val keystoreProps = Properties().apply {
    providers.fileContents(rootProject.layout.projectDirectory.file("keystore.properties")).asText.orNull
        ?.let { load(it.reader()) }
}
fun signingValue(key: String, env: String): String? =
    keystoreProps.getProperty(key) ?: providers.environmentVariable(env).orNull
val releaseStoreFile = signingValue("storeFile", "MFF_KEYSTORE_FILE")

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
                storeFile = rootProject.file(releaseStoreFile)
                storePassword = signingValue("storePassword", "MFF_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "MFF_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "MFF_KEY_PASSWORD")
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
