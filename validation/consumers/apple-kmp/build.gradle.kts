import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

group = "dev.ondevice.ai.validation"
version = "0.1.0-alpha1"

val sdkGroup = providers.gradleProperty("consumerSdkGroup").getOrElse("io.github.sirkings.ondeviceai")
val sdkVersion = providers.gradleProperty("consumerSdkVersion").getOrElse("0.1.0-alpha1")
val sdkStagingDirectory =
    file(providers.gradleProperty("consumerStagingDirectory").getOrElse("../../../build/maven-staging-alpha"))
val exportedSdkModules =
    listOf(
        "core",
        "adapter-apple",
        "routing",
        "runtime",
        "apple-bindings",
        "sessions",
        "structured-output",
        "retrieval",
    )

kotlin {
    jvmToolchain(17)
    val applicationFramework = XCFramework("OnDeviceAI")
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            // Swift companions import the application's sole Kotlin umbrella.
            baseName = "OnDeviceAI"
            isStatic = true
            binaryOption("bundleId", "dev.ondevice.ai.validation.apple.kmp")
            // Normalize final DWARF paths separately from the KLIB IR paths below.
            freeCompilerArgs +=
                "-Xdebug-prefix-map=${rootProject.projectDir.canonicalPath}=.," +
                "/Users/runner/work=third-party,/home/runner/work=third-party"
            binaryOption("debugCompilationDir", ".")
            exportedSdkModules.forEach { module ->
                export("$sdkGroup:$module:$sdkVersion")
            }
            applicationFramework.add(this)
        }
    }
    targets.withType<KotlinNativeTarget>().configureEach {
        compilations.configureEach {
            compileTaskProvider.configure {
                compilerOptions.freeCompilerArgs.add("-Xklib-relative-path-base=${rootProject.projectDir.canonicalPath}")
            }
        }
    }
    sourceSets {
        commonMain.dependencies {
            exportedSdkModules.forEach { module ->
                api("$sdkGroup:$module:$sdkVersion")
            }
        }
    }
}

configurations.configureEach {
    resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}

fun stagedInputSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { source ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = source.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val verifyStagedSdkInputs =
    tasks.register("verifyStagedSdkInputs") {
        group = "verification"
        description = "Binds the two iOS compile configurations to the exact staged SDK release KLIB bytes."
        // No outputs: immutable-coordinate cache hits must never skip this check.
        doLast {
            check(!sdkVersion.endsWith("-SNAPSHOT")) { "SDK input binding requires an immutable release version" }
            val configurationNames = listOf("iosArm64CompileKlibraries", "iosSimulatorArm64CompileKlibraries")
            val bindings = mutableListOf<String>()
            configurationNames.forEach { configurationName ->
                val sdkArtifacts =
                    configurations.getByName(configurationName).incoming.artifacts.artifacts.filter { artifact ->
                        val component = artifact.id.componentIdentifier as? ModuleComponentIdentifier
                        component?.group == sdkGroup
                    }
                check(sdkArtifacts.isNotEmpty()) { "An iOS compile configuration resolved no SDK artifacts" }
                sdkArtifacts.forEach { artifact ->
                    val component = artifact.id.componentIdentifier as ModuleComponentIdentifier
                    check(component.version == sdkVersion) { "An iOS compile configuration resolved an unexpected SDK version" }
                    check(artifact.file.extension == "klib") { "An iOS SDK compile input is not a KLIB" }
                    val staged =
                        sdkStagingDirectory.resolve(
                            sdkGroup.replace('.', '/') + "/${component.module}/$sdkVersion/${component.module}-$sdkVersion.klib",
                        )
                    check(staged.isFile && !Files.isSymbolicLink(staged.toPath())) { "A staged SDK KLIB is missing or unsafe" }
                    val resolvedHash =
                        runCatching { stagedInputSha256(artifact.file) }
                            .getOrElse { error("A resolved SDK KLIB could not be hashed") }
                    val stagedHash =
                        runCatching { stagedInputSha256(staged) }
                            .getOrElse { error("A staged SDK KLIB could not be hashed") }
                    check(resolvedHash == stagedHash) { "A resolved SDK KLIB differs from its staged release bytes" }
                    bindings += "$configurationName:${component.module}:$sdkVersion:$stagedHash"
                }
            }
            val manifestHash =
                MessageDigest.getInstance("SHA-256").digest(bindings.sorted().joinToString("\n").toByteArray())
                    .joinToString("") { "%02x".format(it) }
            logger.lifecycle(
                "Staged SDK inputs verified: configurationCount=${configurationNames.size} artifactCount=${bindings.size} manifestSha256=$manifestHash",
            )
        }
    }

listOf("linkReleaseFrameworkIosArm64", "linkReleaseFrameworkIosSimulatorArm64", "assembleOnDeviceAIReleaseXCFramework")
    .forEach { name -> tasks.named(name) { dependsOn(verifyStagedSdkInputs) } }
