plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jagan.phonefileserver"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.jagan.phonefileserver"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "1.6.3"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    // FFmpeg/FFprobe extract embedded text subtitle tracks and convert them to browser-compatible WebVTT.
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.7")
}
