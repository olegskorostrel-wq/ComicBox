plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.comicbox.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.comicbox.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 13
        versionName = "0.1.12"
        // Optional smaller test APK for arm64 phones. Default builds still support emulators.
        if (providers.gradleProperty("comicBoxArm64").orNull == "true") {
            ndk { abiFilters += "arm64-v8a" }
        }
        testInstrumentationRunner = "com.comicbox.app.LinkChecks"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }

// Translation runs on-device after the user requests language packs.
dependencies {
    implementation(libs.ml.translate)
    implementation(libs.ml.language)
    implementation(libs.ml.latin)
    implementation(libs.ml.japanese)
    implementation(libs.ml.chinese)
    implementation(libs.ml.korean)
    implementation(libs.ml.devanagari)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.coil.compose)
    implementation(libs.zoomable)
}
