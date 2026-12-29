// Top-level build file. The Android Gradle Plugin and the Kotlin Android plugin
// are pinned here so the CI workflow (added in a follow-up PR) and a local build
// use the exact same versions. No Gradle wrapper jar is committed: run the build
// with a matching Gradle (see android/README.md). The library plugin is pinned the
// same way for the aoa-recv module (#19 step 3), which is part of this build.
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("com.android.library") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
}