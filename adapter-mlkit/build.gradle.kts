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
        namespace = "dev.ondevice.ai.mlkit"
        compileSdk = 36
        minSdk = 26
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
            api("com.google.mlkit:genai-prompt:1.0.0-beta4")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
    }
}

dependencies {
    constraints {
        add(kotlin.sourceSets.getByName("androidMain").implementationConfigurationName, libs.guava.android.get()) {
            because(
                "Upgrade transitive Android Guava for CVE-2020-8908, CVE-2023-2976 and CVE-2026-102554",
            )
        }
    }
}
