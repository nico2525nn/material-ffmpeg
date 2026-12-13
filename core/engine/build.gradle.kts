plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.materialffmpeg.engine"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) { minorApiLevel = 1 }
    }
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        ndk { abiFilters += (providers.gradleProperty("mff.abis").orNull?.split(",") ?: listOf("arm64-v8a", "x86_64")) }
        externalNativeBuild {
            // Link libc++ statically: some external libraries (x265, zimg, ...) are C++
            cmake { arguments += listOf("-DANDROID_STL=c++_static") }
        }
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    externalNativeBuild {
        cmake {
            path = file("../../native/bridge/CMakeLists.txt")
            version = libs.versions.cmake.get()
        }
    }

    buildFeatures { aidl = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    androidTestImplementation(project(":core:command"))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
