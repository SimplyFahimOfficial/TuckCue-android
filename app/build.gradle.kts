plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "dev.tuckcue.app"
    // Compose 1.13 requires 37.1 or newer.
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "dev.tuckcue.app"
        minSdk = 28
        targetSdk = 37
        versionCode = 6
        versionName = "0.6.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // These only make sense when a script has prepared the device for them.
        testInstrumentationRunnerArguments["notAnnotation"] = "dev.tuckcue.app.ScriptOnly"
    }

    // The release key lives outside Git; see docs/RELEASE_SIGNING.md. Without it the release build is unsigned.
    val signing = listOf("TUCKCUE_KEYSTORE", "TUCKCUE_KEYSTORE_PASSWORD", "TUCKCUE_KEY_ALIAS", "TUCKCUE_KEY_PASSWORD")
        .map { providers.environmentVariable(it).orElse(providers.gradleProperty(it)).orNull?.takeIf(String::isNotEmpty) }
    if (signing.any { it != null }) {
        require(signing.all { it != null }) { "Set all four TUCKCUE signing values, or none" }
        signingConfigs.create("release") {
            storeFile = file(signing[0]!!)
            storePassword = signing[1]
            keyAlias = signing[2]
            keyPassword = signing[3]
        }
    }

    buildTypes {
        // shortcut: no 32-bit ABIs, add armeabi-v7a if the owner's phone is 32-bit only.
        debug {
            // x86_64 is for emulators.
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        release {
            // CI overrides this to smoke-test the shrunk build on an x86_64 emulator.
            ndk { abiFilters += providers.gradleProperty("releaseAbi").getOrElse("arm64-v8a") }
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        // Traineddata is copied out once; storing it uncompressed avoids a second inflate.
        noCompress += "traineddata"
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// The migration test builds a database from the exported schema of the previous version.
androidComponents {
    onVariants { variant ->
        variant.androidTest?.sources?.assets?.addStaticSourceDirectory("schemas")
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.sqlite)
    implementation(libs.sqlcipher)
    implementation(libs.work.runtime)
    implementation(libs.tink)
    implementation(libs.tesseract)
    implementation(libs.serialization.json)
    implementation(libs.coroutines.android)
    // Maintained HTML parser; OkHttp for its DNS hook, which plain HttpURLConnection lacks.
    implementation(libs.jsoup)
    implementation(libs.okhttp)

    testImplementation(libs.junit)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.espresso)
    androidTestImplementation(libs.androidx.test.junit)
    kspAndroidTest(libs.room.compiler)
}
