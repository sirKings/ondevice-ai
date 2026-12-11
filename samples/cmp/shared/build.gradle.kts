plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ktlint)
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "dev.ondevice.ai.sample.cmp.shared"
        compileSdk {
            version =
                release(37) {
                    minorApiLevel = 1
                }
        }
        minSdk = 26
        withHostTestBuilder {}.configure {}
    }
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "CmpSample"
            // Native iOS adapters carry their system linkage in this app-owned framework.
            isStatic = false
            binaryOption("bundleId", "dev.ondevice.ai.sample.cmp.shared")
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(project(":runtime"))
            implementation(libs.coroutines.core)
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        iosMain.dependencies {
            implementation(project(":adapter-apple-ios"))
        }
    }
}
