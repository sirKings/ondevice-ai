plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kover)
}

kotlin {
    explicitApi()
    jvmToolchain(17)
    jvm()
    android {
        namespace = "dev.ondevice.ai.retrieval"
        compileSdk = 36
        minSdk = 24
        withHostTestBuilder {}.configure {}
    }
    iosArm64()
    iosSimulatorArm64()

    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()

    sourceSets {
        commonMain.dependencies {
            api(project(":core"))
            api(project(":routing"))
            api(libs.coroutines.core)
            implementation(project(":runtime"))
            implementation(libs.okio.core)
            implementation(libs.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
    }
}
