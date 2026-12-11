import groovy.json.JsonOutput
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

val sdkGroup = "@@SDK_GROUP@@"
val sdkVersion = "@@SDK_VERSION@@"
val runtimeModules = listOf("adapter-apple-ios", "adapter-onnx-ios"@@LITERT_MODULE@@)

kotlin {
    jvmToolchain(17)
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "ConsumerCore"
            isStatic = false
            binaryOption("bundleId", "dev.ondevice.ai.validation.nativeconsumer")
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation("$sdkGroup:runtime:$sdkVersion")
        }
        iosMain.dependencies {
            runtimeModules.forEach { implementation("$sdkGroup:$it:$sdkVersion") }
            // The acceptance fixture hashes the notice strings it receives.
            implementation(libs.okio.core)
            implementation(libs.serialization.json)
        }
    }
}

configurations.configureEach {
    resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}

fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

val verifyResolvedSdkInputs =
    tasks.register("verifyResolvedSdkInputs") {
        group = "verification"
        description = "Binds independently resolved iOS SDK KLIBs and their embedded C archives."
        val report = layout.buildDirectory.file("acceptance/resolved-sdk-inputs.json")
        outputs.file(report)
        outputs.upToDateWhen { false }
        doLast {
            val records = mutableListOf<Map<String, Any>>()
            listOf("iosArm64", "iosSimulatorArm64").forEach { target ->
                val artifacts =
                    configurations.getByName("${target}CompileKlibraries").incoming.artifacts.artifacts.filter {
                        (it.id.componentIdentifier as? ModuleComponentIdentifier)?.group == sdkGroup
                    }
                check(artifacts.isNotEmpty()) { "No SDK artifacts resolved for $target" }
                // Immutable releases use Gradle module display names; snapshot
                // downloads can use Maven URL names. Inspect canonical KLIB metadata.
                val nativeBridges =
                    artifacts.filter { artifact ->
                        ZipFile(artifact.file).use { library ->
                            val manifest = Properties()
                            library.getInputStream(checkNotNull(library.getEntry("default/manifest"))).use { manifest.load(it) }
                            manifest.getProperty("interop") == "true" && manifest.getProperty("ir_provider") == "kotlin.native.cinterop"
                        }
                    }
                check(nativeBridges.size == runtimeModules.size) {
                    "All selected iOS runtime cinterop artifacts must resolve transitively for $target"
                }
                val targetSuffix = if (target == "iosArm64") "iosarm64" else "iossimulatorarm64"
                runtimeModules.forEach { runtimeModule ->
                    check(nativeBridges.count {
                        val selected = it.id.componentIdentifier as ModuleComponentIdentifier
                        selected.module in setOf(runtimeModule, "$runtimeModule-$targetSuffix")
                    } == 1) { "A native payload came from a shared contract module rather than $runtimeModule" }
                }
                artifacts.forEach { artifact ->
                    val component = artifact.id.componentIdentifier as ModuleComponentIdentifier
                    check(component.version == sdkVersion && artifact.file.extension == "klib")
                    val row =
                        mutableMapOf<String, Any>(
                            "target" to target,
                            "coordinate" to "${component.group}:${component.module}:${component.version}",
                            "filename" to artifact.file.name,
                            "sizeBytes" to artifact.file.length(),
                            "sha256" to sha256(artifact.file.readBytes()),
                        )
                    if (artifact in nativeBridges) {
                        ZipFile(artifact.file).use { library ->
                            val manifest = library.getInputStream(library.getEntry("default/manifest")).readBytes().decodeToString()
                            check(!manifest.contains("/Users/") && !manifest.contains("/home/")) {
                                "A cinterop manifest retained a publisher home directory"
                            }
                            val native =
                                library.entries().asSequence().filter { it.name.endsWith(".a") }.map { entry ->
                                    val bytes = library.getInputStream(entry).readBytes()
                                    check(bytes.take(8).toByteArray().decodeToString() == "!<arch>\n")
                                    mapOf("member" to entry.name, "sizeBytes" to bytes.size, "sha256" to sha256(bytes))
                                }.toList()
                            check(native.isNotEmpty()) { "A cinterop KLIB contained no embedded static archive" }
                            row["nativeArchives"] = native
                        }
                    }
                    records += row
                }
            }
            report.get().asFile.apply {
                parentFile.mkdirs()
                writeText(JsonOutput.prettyPrint(JsonOutput.toJson(records)) + "\n")
            }
            logger.lifecycle("Independent SDK inputs verified: ${records.size} KLIB inputs; transitive native bridges present")
        }
    }

listOf("linkDebugFrameworkIosArm64", "linkDebugFrameworkIosSimulatorArm64").forEach { name ->
    tasks.named(name).configure { dependsOn(verifyResolvedSdkInputs) }
}
