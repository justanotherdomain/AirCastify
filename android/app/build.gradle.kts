plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
}

/** From a Gradle property or the environment, so no key or password is ever written to a file here. */
fun secret(name: String) = providers.gradleProperty(name).orElse(providers.environmentVariable(name)).orNull

android {
    namespace = "org.aircastify.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "org.aircastify.app"
        minSdk = 26
        targetSdk = 36 // from 37 on, Android 17 asks permission to reach a TV on the local network
        versionCode = 100
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        secret("AIRCASTIFY_KEYSTORE")?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = secret("AIRCASTIFY_KEYSTORE_PASSWORD")
                keyAlias = secret("AIRCASTIFY_KEY_ALIAS")
                keyPassword = secret("AIRCASTIFY_KEY_PASSWORD") ?: storePassword
            }
        }
    }

    buildTypes {
        debug { ndk { abiFilters += "x86_64" } } // for the emulator
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures { compose = true }

    // The helpers are programs named lib*.so. They must be unpacked at install to run, and stay as they were built.
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }

    lint {
        error += "NewApi" // the main test phone runs Android 11
        disable += "OldTargetApi" // see targetSdk
        warningsAsErrors = false
    }

    testOptions.unitTests {
        isIncludeAndroidResources = true
        all {
            it.maxHeapSize = "2g"
            it.systemProperty("roborazzi.test.record", "true")
            it.systemProperty("shots", providers.gradleProperty("shots").getOrElse("${layout.buildDirectory.get()}/shots"))
        }
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.compose)
    implementation(libs.coroutines)
    implementation(libs.media3.session)

    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.junit)
    testImplementation(libs.json) // the one in android.jar is an empty shell outside a phone
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)

    // On a device: first make the videos with src/androidTest/samples.sh
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit)
    androidTestImplementation(libs.uiautomator)
}
