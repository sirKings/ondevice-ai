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
            api(project(":adapter-litert"))
        }
        iosMain.dependencies {
            implementation(libs.serialization.json)
            implementation(libs.okio.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
            implementation(libs.okio.core)
        }
    }
}

apply(from = rootProject.file("gradle/ios-native-bridges.gradle.kts"))

kotlin.sourceSets.configureEach {
    if (name == "iosMain") kotlin.srcDir(tasks.named("prepareLiteRtIosNotices"))
}

kotlin.targets.withType<KotlinNativeTarget>().configureEach {
    if (name == "iosArm64" || name == "iosSimulatorArm64") {
        val targetName = name
        val bridge =
            compilations.getByName("main").cinterops.create("nativeBridge") {
                val prepared = layout.buildDirectory.dir("ios-native-bridge/$targetName")
                definitionFile.set(prepared.map { it.file("bridge.def") })
                packageName("dev.ondevice.ai.litert.cinterop")
                includeDirs.allHeaders(prepared.map { it.dir("include") })
                extraOpts("-Xproject-dir", project.projectDir.absolutePath)
            }
        tasks.named(bridge.interopProcessingTaskName).configure {
            dependsOn("prepare${targetName.replaceFirstChar(Char::uppercase)}NativeBridge")
            inputs.dir(layout.buildDirectory.dir("ios-native-bridge/$targetName"))
        }
    }
}
