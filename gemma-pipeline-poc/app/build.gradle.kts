plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.travel2chicago.gemmapipeline"
    compileSdk = 35
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.travel2chicago.gemmapipeline"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0-gemma-pipeline-poc"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-Wall", "-Wextra")
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            // webrtc-aec3-kmp 1.0.3 is published with Kotlin 2.4 metadata; the
            // project is on 2.3. The API we use is plain functions/interfaces,
            // so reading the newer metadata is safe.
            freeCompilerArgs.add("-Xskip-metadata-version-check")
        }
    }

    buildFeatures {
        compose = true
        prefab = true
    }

    packaging {
        // silero_vad.onnx in assets/ must not be compressed (mmap-friendly).
        androidResources {
            noCompress += listOf("onnx")
        }
    }

    testOptions {
        unitTests {
            // android.util.Log calls return 0 instead of throwing
            // "method not mocked" — the vad/chunker/ast classes log
            // diagnostics that we don't want to thread through a fake.
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.oboe)
    implementation(libs.onnxruntime.android)
    implementation(libs.litertlm.android)

    // WebRTC AECM (software echo cancellation for external mic + BT speaker
    // combos, where the HAL AEC in InputPreset::VoiceCommunication doesn't
    // reach the downstream USB/BT signal path). Prebuilt AAR from
    // github.com/theeasiestway/android-webrtc-aecm — vendored into app/libs/
    // because no Maven artifact exists. Exposes `ru.theeasiestway.libaecm.AEC`
    // (see AecProcessor.kt for the Kotlin wrapper).
    implementation(files("libs/libaecm-release.aar"))

    // WebRTC AEC3 (echo canceller with continuous delay estimation). Offline
    // evaluation on the device echo dataset: locks onto the ~504 ms BT delay,
    // median echo RMS -35 dB, voice intact (tools/aec3-offline/).
    implementation("cn.enaium.webrtc.aec3:webrtc-aec3-kmp:1.0.3")

    // Moonshine Voice (ASR for the ASR -> MT cascade, docs/plan-cascada-2026-10.md).
    // Built by tools/vendor_moonshine.py: arm64 only and WITHOUT its bundled
    // libonnxruntime.so, which would collide with onnxruntime-android (pinned
    // to the same 1.23.2 that Moonshine was built against).
    implementation(files("libs/moonshine-voice-0.1.5-noort.aar"))
    implementation("androidx.appcompat:appcompat:1.6.1")   // Transcriber.loadFromAssets signature

    // ML Kit on-device translation (NMT, es->en model ~30 MB downloaded once
    // through Play services). Terms require Google attribution in the UI.
    implementation("com.google.mlkit:translate:17.0.3")

    // WebSocket client for cloud realtime ASR (AssemblyAI, 2026-12-08 experiment).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303") // real org.json: the android.jar stub returns nulls
    testImplementation(libs.mockk)
    testImplementation(libs.turbine)
    testImplementation(libs.kotlinx.coroutines.test)
}

// webrtc-aec3-kmp-android 1.0.3 declares minCompileSdk=37 in its AAR metadata,
// but it is a thin JNI wrapper that uses no API 36/37 surface. AGP 8.7.3 tops
// out at compileSdk 35, so skip only the metadata gate (runtime is unaffected).
tasks.matching { it.name.startsWith("check") && it.name.endsWith("AarMetadata") }
    .configureEach { enabled = false }
