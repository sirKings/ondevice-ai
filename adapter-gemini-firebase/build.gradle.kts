plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kover)
}

kotlin {
    explicitApi()
    jvmToolchain(17)
    android {
        namespace = "dev.ondevice.ai.gemini.firebase"
        compileSdk = 36
        minSdk = 24
        withHostTestBuilder {}.configure {}
    }

    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()

    sourceSets {
        commonMain.dependencies {
            api(project(":core"))
            api(libs.coroutines.core)
        }
        androidMain.dependencies {
            api(project.dependencies.platform(libs.firebase.bom))
            api("com.google.firebase:firebase-common")
            implementation("com.google.firebase:firebase-ai")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
            implementation(project(":runtime"))
        }
    }
}
