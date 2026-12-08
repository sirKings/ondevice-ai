plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kover)
}

// The official 0.20.0 AAR contains Java 25 class files. Keep our compiler at 17,
// but use a compatible launcher for tests that load the real Android SDK classes.
val sdkTestToolchains = extensions.getByType<JavaToolchainService>()
tasks.withType<Test>().configureEach {
    if (name == "testAndroidHostTest") {
        javaLauncher.set(sdkTestToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    }
}

kotlin {
    explicitApi()
    jvmToolchain(17)
    jvm()
    android {
        namespace = "dev.ondevice.ai.litert"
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
            api(project(":local-resources"))
        }
        androidMain.dependencies {
            implementation(libs.litertlm.android)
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
            because("Guava 33.7.2-android fixes CVE-2026-102554 in the Android runtime dependency graph")
        }
    }
}
