// The Android plugin brings an older Kotlin, so ask for the one the Compose compiler matches
buildscript {
    dependencies { classpath(libs.kotlin.gradle) }
}
plugins {
    alias(libs.plugins.android) apply false
    alias(libs.plugins.compose) apply false
}
