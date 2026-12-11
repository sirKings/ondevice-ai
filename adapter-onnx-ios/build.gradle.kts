import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest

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
            api(project(":adapter-onnx"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
    }
}

apply(from = rootProject.file("gradle/ios-native-bridges.gradle.kts"))

kotlin.sourceSets.configureEach {
    if (name == "iosMain") kotlin.srcDir(tasks.named("prepareOnnxIosNotices"))
}

kotlin.targets.withType<KotlinNativeTarget>().configureEach {
    if (name == "iosArm64" || name == "iosSimulatorArm64") {
        val targetName = name
        val bridge =
            compilations.getByName("main").cinterops.create("nativeBridge") {
                definitionFile.set(layout.buildDirectory.file("ios-native-bridge/$targetName/bridge.def"))
                packageName("dev.ondevice.ai.onnx.cinterop")
                includeDirs.allHeaders(rootProject.file("apple/Sources/COnnxBridge/include"))
                extraOpts("-Xproject-dir", project.projectDir.absolutePath)
            }
        tasks.named(bridge.interopProcessingTaskName).configure {
            dependsOn("prepare${targetName.replaceFirstChar(Char::uppercase)}NativeBridge")
            inputs.dir(layout.buildDirectory.dir("ios-native-bridge/$targetName"))
        }
    }
}

tasks.withType<KotlinNativeSimulatorTest>().configureEach {
    val fixtures = rootProject.file("native-test-fixtures/onnx")
    inputs.dir(fixtures)
    environment("ONDEVICE_ONNX_FIXTURE_DIRECTORY", fixtures.absolutePath)
    // simctl forwards only SIMCTL_CHILD_* entries to the spawned iOS process.
    environment("SIMCTL_CHILD_ONDEVICE_ONNX_FIXTURE_DIRECTORY", fixtures.absolutePath)
}
