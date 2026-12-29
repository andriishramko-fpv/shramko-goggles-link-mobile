plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The shared UI in ../ui is the single source of truth. It is copied into the
// build output at build time and served from the app's assets, so the files are
// never duplicated in git (issue #7).
val copyUiAssets = tasks.register<Copy>("copyUiAssets") {
    from(rootProject.file("../ui"))
    into(layout.buildDirectory.dir("generated/ui-assets"))
}

android {
    namespace = "com.shramko.goggleslink.mobile"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.shramko.goggleslink.mobile"
        // minSdk 33: the AOA liveview receiver (aoa-recv, #19 step 3) sets its floor
        // at API 33 for the USB accessory APIs it uses, and the app shell's live view
        // drives that module, so the app floor rises with it. The launcher icon stays
        // a pure vector drawable, so no committed PNG fallback is needed either way
        // (issue #7 forbids committed binaries).
        minSdk = 33
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(layout.buildDirectory.dir("generated/ui-assets"))
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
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
    // WebViewAssetLoader serves the ui/ assets over the reserved appassets domain
    // so the page's fetch() of the i18n and ecosystem JSON files works (issue #7).
    implementation("androidx.webkit:webkit:1.12.1")
    // The AOA liveview receiver (#19 step 3): discovery, the USB accessory session,
    // the MediaCodec preview and the record-copy. The app shell's AoaLiveActivity
    // drives it (docs/research/goggles3-aoa-liveview-protocol.md).
    implementation(project(":aoa-recv"))
}

// Make sure the UI is copied before the assets are merged into the APK.
tasks.named("preBuild") {
    dependsOn(copyUiAssets)
}