import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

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
        namespace = "dev.ondevice.ai.apple"
        compileSdk = 36
        minSdk = 24
        withHostTestBuilder {}.configure {}
    }
    val framework = XCFramework("OnDeviceAI")
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "OnDeviceAI"
            isStatic = true
            export(project(":core"))
            framework.add(this)
        }
    }

    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()

    sourceSets {
        commonMain.dependencies {
            api(project(":core"))
            api(libs.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
    }
}

tasks.register<Sync>("syncAppleFramework") {
    group = "build"
    description = "Builds the debug XCFramework used by the local Swift companion package."
    dependsOn("assembleOnDeviceAIDebugXCFramework")
    from(layout.buildDirectory.dir("XCFrameworks/debug/OnDeviceAI.xcframework"))
    into(rootProject.layout.projectDirectory.dir("apple/Frameworks/OnDeviceAI.xcframework"))
}
