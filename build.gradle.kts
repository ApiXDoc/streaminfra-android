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
    // StreamInfraBroadcaster — camera capture (CameraX) + MediaCodec encode → /ingest
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    // video playback — app side adds:
    // implementation("androidx.media3:media3-exoplayer:1.4.1")
    // implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
}
