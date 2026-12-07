plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "consumer.android"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.ondevice.ai.consumer.smoke"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "artifact-smoke"
        ndk.abiFilters += "arm64-v8a"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("dev.ondevice.ai:runtime:0.1.0-SNAPSHOT")
    implementation("dev.ondevice.ai:adapter-litert:0.1.0-SNAPSHOT")
    implementation("dev.ondevice.ai:adapter-onnx:0.1.0-SNAPSHOT")
}

configurations.configureEach {
    resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}
