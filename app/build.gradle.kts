plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.shosta.app"
    compileSdk = 36

    ndkVersion = "29.0.13113456"

    defaultConfig {
        applicationId = "ai.shosta.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 12
        versionName = "0.2.2"

        // ------------------------------------------------------------------
        // Both ARM ABIs are packaged into every APK/AAB. Android picks the
        // matching native library automatically at install/run time:
        //   * armeabi-v7a -> 32-bit devices (e.g. Samsung Galaxy M02s SM-M025F)
        //   * arm64-v8a   -> 64-bit devices
        // NOTE: do not "simplify" this to a single ABI. 32-bit support is a
        // core product requirement of Shosta AI.
        // ------------------------------------------------------------------
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DANDROID_STL=c++_static",
                    // llama.cpp / ggml options. The authoritative defaults also
                    // live in app/src/main/cpp/CMakeLists.txt (used by the CI
                    // feasibility jobs that invoke CMake directly).
                    "-DBUILD_SHARED_LIBS=OFF",
                    "-DGGML_NATIVE=OFF",
                    "-DGGML_OPENMP=OFF",
                    "-DGGML_BACKEND_DL=OFF",
                    "-DGGML_CPU_ALL_VARIANTS=OFF",
                    "-DGGML_CPU_KLEIDIAI=OFF",
                    "-DLLAMA_BUILD_TESTS=OFF",
                    "-DLLAMA_BUILD_EXAMPLES=OFF",
                    "-DLLAMA_BUILD_TOOLS=OFF",
                    "-DLLAMA_BUILD_COMMON=ON",
                    "-DLLAMA_CURL=OFF",
                    "-DLLAMA_OPENSSL=OFF",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            // 3.31.6 = the version proven with AGP 8.13.2 in llama.cpp's own
            // Android example at the pinned revision.
            version = "3.31.6"
        }
    }

    signingConfigs {
        // Stable prototype sideload key, committed to the repository so every
        // CI run produces APKs that install over the previous build. A fresh
        // per-run debug keystore made every artifact signature-incompatible
        // ("App not installed as package conflicts with an existing app").
        // PUBLIC BY DESIGN - prototype sideloading only. Replace with a real
        // upload keystore (not committed) before any Play distribution.
        getByName("debug") {
            storeFile = rootProject.file("signing/shosta-ci.p12")
            storeType = "PKCS12"
            storePassword = "shosta-ci-prototype"
            keyAlias = "shosta-ci"
            keyPassword = "shosta-ci-prototype"
        }
    }

    buildFeatures {
        compose = true
        // Generates BuildConfig.VERSION_NAME/VERSION_CODE so the crash
        // diagnostics report the shipped version instead of a hardcoded string.
        buildConfig = true
    }

    buildTypes {
        release {
            // Prototype: keep R8 off so the JNI surface stays trivially
            // inspectable. Re-enable with proper keep rules for production.
            isMinifyEnabled = false
            isShrinkResources = false
            // Prototype delivery: signed with the committed CI prototype
            // key (see signingConfigs) so CI artifacts can sideload and
            // update one another. Replace with a real upload key before
            // any Play Store distribution.
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        jvmToolchain(17)
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    // Startup-crash regression test for the lazy VoiceController (needs a real
    // Application instance on the JVM).
    testImplementation(libs.robolectric)

    // Voice (Chunk 6): tar.bz2 extraction of the offline voice packs.
    implementation("org.apache.commons:commons-compress:1.27.1")
}