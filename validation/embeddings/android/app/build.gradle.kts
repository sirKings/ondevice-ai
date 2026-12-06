plugins {
    id("com.android.application")
    id("org.jlleitschuh.gradle.ktlint")
}

android {
    namespace = "dev.ondevice.ai.validation.embeddings"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.ondevice.ai.validation.embeddings"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-validation"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testInstrumentationRunnerArguments["disableAnalytics"] = "true"
        ndk.abiFilters += "arm64-v8a"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("androidTest").assets.directories += "build/verifiedAssets"
    androidResources.noCompress += "onnx"
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("dev.ondevice.ai:adapter-onnx:0.1.0-SNAPSHOT")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.21")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
}
