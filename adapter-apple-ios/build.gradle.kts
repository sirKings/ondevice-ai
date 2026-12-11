import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ktlint)
}

kotlin {
    explicitApi()
    jvmToolchain(17)
    iosArm64()
    iosSimulatorArm64()

    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()

    sourceSets {
        commonMain.dependencies {
            api(project(":adapter-apple"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
    }
}

apply(from = rootProject.file("gradle/ios-native-bridges.gradle.kts"))

kotlin.targets.withType<KotlinNativeTarget>().configureEach {
    if (name == "iosArm64" || name == "iosSimulatorArm64") {
        val targetName = name
        val bridge =
            compilations.getByName("main").cinterops.create("nativeBridge") {
                definitionFile.set(layout.buildDirectory.file("ios-native-bridge/$targetName/bridge.def"))
                packageName("dev.ondevice.ai.apple.cinterop")
                includeDirs.allHeaders(rootProject.file("apple-bridge/include"))
                // Relative libraryPaths in the KLIB remain independent of the publisher workspace.
                extraOpts("-Xproject-dir", project.projectDir.absolutePath)
            }
        tasks.named(bridge.interopProcessingTaskName).configure {
            dependsOn("prepare${targetName.replaceFirstChar(Char::uppercase)}NativeBridge")
            inputs.dir(layout.buildDirectory.dir("ios-native-bridge/$targetName"))
        }
    }
}
