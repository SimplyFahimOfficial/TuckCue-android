// Test-only module: compares OCR engines without adding ML Kit to the app.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.tuckcue.ocrbench"
    // Compose 1.13 requires 37.1 or newer.
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    androidResources { noCompress += "traineddata" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Reuse the app's vendored traineddata instead of committing a second copy.
androidComponents {
    onVariants { variant ->
        variant.androidTest?.sources?.assets?.addStaticSourceDirectory("../app/src/main/assets")
    }
}

dependencies {
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.tesseract)
    androidTestImplementation(libs.mlkit.text.latin)
    androidTestImplementation(libs.mlkit.text.devanagari)
}
