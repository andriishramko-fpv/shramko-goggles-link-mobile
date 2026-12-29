// Shramko Goggles Link Mobile - the Goggles 3 AOA liveview receiver (#19 step 3).
//
// An Android library: the receiver's core (the LogicLink tunnel demultiplexer and the access-unit
// reconstruction) stays pure Kotlin with no android.* imports, so its JVM unit tests run on any
// computer; the Android glue -- the AOA USB discovery, the MediaCodec decode into a SurfaceView and
// the MediaMuxer record-copy -- lives beside it and compiles against the platform
// (docs/research/goggles3-aoa-liveview-protocol.md).
//
// The plugin versions are pinned by the root build.gradle.kts: the module is part of
// the app shell's composite build, so its JVM tests run with :aoa-recv:test from the
// android/ folder.
plugins {
    id("com.android.library")
    kotlin("android")
}

android {
    namespace = "org.shramko.goggleslink.aoarecv"
    compileSdk = 34

    defaultConfig {
        // AOA accessory mode (UsbManager.requestAccessoryMode) arrived in Android 13.
        minSdk = 33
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
    // JUnit 4: the core's tests are plain JVM unit tests, no device needed.
    testImplementation("junit:junit:4.13.2")
}