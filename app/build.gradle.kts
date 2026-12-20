plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.cameratesy.probe"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.cameratesy.probe"
        minSdk = 31
        targetSdk = 36
        versionCode = 117
        versionName = "1.0.17"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // The key every CamRaw APK is signed with (keystore/README.md) is not kept in git. Put it at
    // keystore/camraw-debug.keystore (git-ignored); without it the build signs with Android's own
    // ~/.android/debug.keystore, so an APK from a machine that has neither will not install over the app.
    signingConfigs {
        getByName("debug") {
            val key = rootProject.file("keystore/camraw-debug.keystore")
            if (key.exists()) {
                storeFile = key
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Personal sideload build: sign with the debug key so it installs without setup.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Models are large; never compress them so they can be streamed out of the APK.
    androidResources { noCompress += listOf("onnx", "tflite", "bin") }

    packaging {
        // QNN HTP needs real .so files on disk (DSP loads the skel libs by path).
        jniLibs { useLegacyPackaging = true }
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    // ONNX Runtime with the Qualcomm QNN execution provider (NPU/HTP + QNN GPU) + CPU.
    implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")
    // LiteRT (TFLite) for the CPU (XNNPACK) and GPU delegate path.
    implementation("com.google.ai.edge.litert:litert:1.4.1")
    implementation("com.google.ai.edge.litert:litert-gpu:1.4.1")
    implementation("com.google.ai.edge.litert:litert-gpu-api:1.4.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")     // real org.json for unit tests (Android's is a stub there)
}

tasks.withType<Test>().configureEach {
    systemProperty("burst.photo", System.getProperty("burst.photo") ?: "")
    systemProperty("burst.out", System.getProperty("burst.out") ?: "")
    for (k in listOf("raw.in", "raw.luts", "raw.out", "raw.dbg", "raw.over", "noise.in", "noise.out", "dev.in", "dev.out", "dev.lut", "dev.gpustats")) systemProperty(k, System.getProperty(k) ?: "")
    testLogging { showStandardStreams = true }
    maxHeapSize = "3g"
}
