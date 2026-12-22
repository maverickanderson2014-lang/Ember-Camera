plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
val runNo = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
android {
    namespace = "app.ember.camera"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.ember.camera"
        minSdk = 29
        targetSdk = 34
        versionCode = runNo
        versionName = "1.$runNo"
        // The S25 (and every recent phone) is 64-bit ARM, so skip the other chip types to keep the app small.
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    signingConfigs {
        create("rel") {
            storeFile = file("../ember.jks")
            storePassword = "emberkeys"
            keyAlias = "ember"
            keyPassword = "emberkeys"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("rel")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false; checkReleaseBuilds = false }
}
dependencies {
    val cx = "1.5.1"
    implementation("androidx.camera:camera-core:$cx")
    implementation("androidx.camera:camera-camera2:$cx")
    implementation("androidx.camera:camera-lifecycle:$cx")
    implementation("androidx.camera:camera-video:$cx")
    implementation("androidx.camera:camera-view:$cx")
    implementation("androidx.camera:camera-extensions:$cx")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
    val m3 = "1.4.1"
    implementation("androidx.media3:media3-transformer:$m3")
    implementation("androidx.media3:media3-effect:$m3")
    implementation("androidx.media3:media3-common:$m3")
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
}
