// This convention is applied only by adapters with native iOS implementations.
// Producers run only when their target cinterop is requested. Consumers receive
// the complete native archives in the published KLIB and never run these tasks.
val bridgeKind =
    when (project.name) {
        "adapter-apple-ios" -> "apple"
        "adapter-onnx-ios" -> "onnx"
        "adapter-litert-ios" -> "litert"
        else -> error("The native iOS bridge convention is adapter-specific")
    }
val repositoryDirectory = rootProject.layout.projectDirectory
val archivePreparer = repositoryDirectory.file("build-support/ios-interop/prepare_native_bridge.py")
val nativeHostIsMac = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
val xcodeVersion = providers.exec { commandLine("xcodebuild", "-version") }.standardOutput.asText
val litertStaticBundle =
    providers.gradleProperty("ios.litert.staticBundle").map { rootProject.file(it) }.orElse(
        provider { repositoryDirectory.dir("build/native-ios-cache/litertlm-0.20.0-ios-cpu1").asFile },
    )
val onnxArchive =
    providers.gradleProperty("ios.onnx.archive").map { rootProject.file(it) }.orElse(
        provider {
            repositoryDirectory
                .file(
                    "build/native-ios-cache/onnxruntime.xcframework.zip",
                ).asFile
        },
    )

listOf("iosArm64", "iosSimulatorArm64").forEach { targetName ->
    val prepared = layout.buildDirectory.dir("ios-native-bridge/$targetName")
    tasks.register<Exec>("prepare${targetName.replaceFirstChar(Char::uppercase)}NativeBridge") {
        group = "build"
        description = "Builds the producer-only $targetName $bridgeKind native archive."
        inputs.file(archivePreparer)
        inputs.property("bridgeKind", bridgeKind)
        inputs.property("targetName", targetName)
        onlyIf("Native iOS archives require a macOS producer") { nativeHostIsMac }
        if (nativeHostIsMac) {
            inputs.property("xcodeVersion", xcodeVersion)
            inputs.property("developerDirectory", providers.environmentVariable("DEVELOPER_DIR").orElse("default"))
        }
        if (bridgeKind == "apple") {
            inputs.dir(repositoryDirectory.dir("apple-bridge/Sources"))
            inputs.dir(repositoryDirectory.dir("apple-bridge/include"))
            inputs.file(repositoryDirectory.file("apple/Sources/OnDeviceAIConstraints/ConstraintSchema.swift"))
            inputs.file(repositoryDirectory.file("apple/Sources/OnDeviceAIConstraints/AppleModelReadiness.swift"))
        } else if (bridgeKind == "onnx" && nativeHostIsMac) {
            // Provider evaluation is task execution/input snapshotting only;
            // Android/JVM configuration never opens or downloads the archive.
            inputs.file(onnxArchive)
            inputs.file(repositoryDirectory.file("validation/dependencies/native-components.json"))
            inputs.dir(repositoryDirectory.dir("apple/Sources/COnnxBridge"))
            inputs.dir(repositoryDirectory.dir("apple/Sources/OnDeviceAIOnnx/Resources"))
        } else if (bridgeKind == "litert" && nativeHostIsMac) {
            inputs.dir(litertStaticBundle).optional()
            inputs.file(repositoryDirectory.file("build-support/ios-interop/litert-notices/inventory.json"))
        }
        outputs.dir(prepared)
        doFirst {
            commandLine(
                listOf(
                    "python3",
                    archivePreparer.asFile.absolutePath,
                    "--repository",
                    repositoryDirectory.asFile.absolutePath,
                    "--project",
                    project.projectDir.absolutePath,
                    "--kind",
                    bridgeKind,
                    "--target",
                    targetName,
                    "--output",
                    prepared.get().asFile.absolutePath,
                ) +
                    when (bridgeKind) {
                        "onnx" -> listOf("--onnx-archive", onnxArchive.get().absolutePath)
                        "litert" -> {
                            val bundle = litertStaticBundle.get()
                            check(bundle.isDirectory) {
                                "Run python3 build-support/litert-static/prepare_bundle.py or set -Pios.litert.staticBundle=/path/to/reviewed/static/bundle"
                            }
                            listOf("--litert-static-bundle", bundle.absolutePath)
                        }
                        else -> emptyList()
                    },
            )
        }
    }
}

if (bridgeKind == "litert") {
    tasks.register<Exec>("prepareLiteRtIosNotices") {
        group = "build"
        description = "Generates portable original notice/source accessors for the source-built LiteRT iOS runtime."
        val generated = layout.buildDirectory.dir("generated/litert-native-notices/iosMain")
        inputs.file(archivePreparer)
        inputs.dir(repositoryDirectory.dir("build-support/ios-interop/litert-notices"))
        outputs.dir(generated)
        commandLine(
            "python3",
            archivePreparer.asFile.absolutePath,
            "--repository",
            repositoryDirectory.asFile.absolutePath,
            "--project",
            project.projectDir.absolutePath,
            "--kind",
            "litert-notices",
            "--output",
            generated.get().asFile.absolutePath,
        )
    }
}

if (bridgeKind == "onnx") {
    tasks.register<Exec>("prepareOnnxIosNotices") {
        group = "build"
        description = "Generates the iOS consumer accessor for original pinned ONNX Runtime notices."
        val generated = layout.buildDirectory.dir("generated/onnx-native-notices/iosMain")
        inputs.file(archivePreparer)
        inputs.file(repositoryDirectory.file("validation/dependencies/native-components.json"))
        inputs.dir(repositoryDirectory.dir("apple/Sources/OnDeviceAIOnnx/Resources"))
        inputs.file(repositoryDirectory.file("validation/notices/native-source-information.md"))
        outputs.dir(generated)
        commandLine(
            "python3",
            archivePreparer.asFile.absolutePath,
            "--repository",
            repositoryDirectory.asFile.absolutePath,
            "--project",
            project.projectDir.absolutePath,
            "--kind",
            "onnx-notices",
            "--output",
            generated.get().asFile.absolutePath,
        )
    }
}
