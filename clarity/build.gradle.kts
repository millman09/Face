plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.clarity"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.clarity"
        // Android 10: saving to the gallery needs no storage permission, and Media3 can
        // tone-map HDR phone footage to SDR with OpenGL.
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // The AI runtime's native code, for phones (64- and 32-bit ARM) and the
            // x86_64 emulator. 32-bit x86 would add 9 MB for no phone in use.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    buildFeatures {
        viewBinding = true
    }

    androidResources {
        // The AI model is read straight from the APK, which needs it stored uncompressed.
        noCompress += "tflite"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.material)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.effect)
    implementation(libs.androidx.media3.transformer)
    // Runs the AI upscaling model, on the GPU where possible.
    implementation(libs.litert)
    implementation(libs.litert.gpu)
    testImplementation(libs.junit)
}
