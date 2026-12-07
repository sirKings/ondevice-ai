plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
    jvm()
    iosArm64()
    iosSimulatorArm64()
    sourceSets {
        commonMain.dependencies {
            implementation("dev.ondevice.ai:runtime:0.1.0-SNAPSHOT")
            implementation("dev.ondevice.ai:sessions:0.1.0-SNAPSHOT")
            implementation("dev.ondevice.ai:structured-output:0.1.0-SNAPSHOT")
            implementation("dev.ondevice.ai:retrieval:0.1.0-SNAPSHOT")
        }
    }
}

configurations.configureEach {
    resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}
