plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.streaminfra"
    compileSdk = 34

    defaultConfig {
        minSdk = 24
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // video playback — app side adds:
    // implementation("androidx.media3:media3-exoplayer:1.4.1")
    // implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
}
