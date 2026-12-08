import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kover)
}

// The aggregate framework and Swift callback bridge keep platform adapters independent.
kotlin {
    explicitApi()
    jvmToolchain(17)
    jvm()
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
    val framework = XCFramework("OnDeviceAI")
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "OnDeviceAI"
            isStatic = true
            // KLIB IR paths and final DWARF paths are distinct inputs. Keep the
            // producer workspace and upstream CI directories out of the binary.
            freeCompilerArgs +=
                "-Xdebug-prefix-map=${rootProject.projectDir.canonicalPath}=.," +
                "/Users/runner/work=third-party,/home/runner/work=third-party"
            binaryOption("debugCompilationDir", ".")
            listOf(
                ":core",
                ":adapter-apple",
                ":local-resources",
                ":adapter-litert",
                ":routing",
                ":runtime",
                ":sessions",
                ":structured-output",
                ":retrieval",
                ":embedding-tokenizer",
                ":adapter-onnx",
            ).forEach {
                export(project(it))
            }
            framework.add(this)
        }
    }
    sourceSets.commonMain.dependencies {
        api(project(":core"))
        api(project(":adapter-apple"))
        api(project(":local-resources"))
        api(project(":adapter-litert"))
        api(project(":routing"))
        api(project(":runtime"))
        api(project(":sessions"))
        api(project(":structured-output"))
        api(project(":retrieval"))
        api(project(":embedding-tokenizer"))
        api(project(":adapter-onnx"))
        implementation(libs.coroutines.core)
    }
    sourceSets.commonTest.dependencies {
        implementation(kotlin("test"))
        implementation(libs.coroutines.test)
    }
}

tasks.register<Sync>("syncAppleFramework") {
    group = "build"
    description = "Builds the debug XCFramework used by the local Swift companion package."
    dependsOn("assembleOnDeviceAIDebugXCFramework")
    onlyIf {
        check(
            layout.buildDirectory
                .dir("XCFrameworks/debug/OnDeviceAI.xcframework")
                .get()
                .asFile.isDirectory,
        ) {
            "The aggregate Kotlin framework was not produced"
        }
        true
    }
    from(layout.buildDirectory.dir("XCFrameworks/debug/OnDeviceAI.xcframework"))
    into(rootProject.layout.projectDirectory.dir("apple/Frameworks/OnDeviceAI.xcframework"))
}
