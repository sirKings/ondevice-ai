import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.AttributeContainer
import org.gradle.api.attributes.Usage

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "consumer.android"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.ondevice.ai.consumer.smoke"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "artifact-smoke"
        ndk.abiFilters += "arm64-v8a"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("dev.ondevice.ai:runtime:0.1.0-SNAPSHOT")
    implementation("dev.ondevice.ai:adapter-litert:0.1.0-SNAPSHOT")
    implementation("dev.ondevice.ai:adapter-onnx:0.1.0-SNAPSHOT")
}

configurations.configureEach {
    resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}

data class PublishedGuavaCheck(
    val configuration: Configuration,
    val adapter: String,
    val sourceConfiguration: String,
    val usage: String,
    val guavaRequired: Boolean,
)

fun <T : Any> copyGuavaAttribute(
    key: Attribute<T>,
    source: AttributeContainer,
    target: AttributeContainer,
) {
    val value = source.getAttribute(key)
    check(value != null) { "Published Guava check has an incomplete Android attribute template" }
    target.attribute(key, value)
}

val publishedGuavaVersion = "33.7.2-android"
val stagedSdkVersion = "0.1.0-SNAPSHOT"
val publishedGuavaChecks =
    listOf("adapter-litert", "adapter-mlkit").flatMap { adapter ->
        listOf("debugCompileClasspath" to Usage.JAVA_API, "debugRuntimeClasspath" to Usage.JAVA_RUNTIME).map { (source, usage) ->
            val name = "publishedGuava" + adapter.removePrefix("adapter-").replaceFirstChar(Char::uppercaseChar) +
                if (usage == Usage.JAVA_API) "Api" else "Runtime"
            val isolated = configurations.create(name) {
                isCanBeResolved = true
                isCanBeConsumed = false
                isVisible = false
                isTransitive = true
                description = "Isolated staged $adapter $usage dependency metadata verification"
            }
            // Each graph has one SDK adapter and no app dependency inheritance.
            // Combining adapters could let one constraint hide the other's bad metadata.
            dependencies.add(isolated.name, "dev.ondevice.ai:$adapter:$stagedSdkVersion")
            PublishedGuavaCheck(isolated, adapter, source, usage, adapter == "adapter-mlkit" || usage == Usage.JAVA_RUNTIME)
        }
    }

tasks.register("verifyPatchedGuava") {
    group = "verification"
    description = "Verify each staged Android adapter's compile/runtime Guava constraints independently"
    doLast {
        publishedGuavaChecks.forEach { selected ->
            val isolated = selected.configuration
            check(isolated.extendsFrom.isEmpty() && isolated.allDependencies.size == 1) {
                "Published Guava checks require independent single-adapter configurations"
            }
            // Copy the real AGP templates after variant creation, preserving typed
            // attributes (including Android/KMP matching), rather than guessing values.
            val source = configurations.getByName(selected.sourceConfiguration).attributes
            check(source.getAttribute(Usage.USAGE_ATTRIBUTE)?.name == selected.usage) {
                "Published Guava check has an unexpected Android usage template"
            }
            source.keySet().forEach { key -> copyGuavaAttribute(key, source, isolated.attributes) }
            val resolved = isolated.incoming.resolutionResult
            check(resolved.allDependencies.none { it is UnresolvedDependencyResult }) {
                "Published Guava check has unresolved dependencies"
            }
            val modules = resolved.allComponents.mapNotNull { it.id as? ModuleComponentIdentifier }
            val sdk = modules.filter {
                it.group == "dev.ondevice.ai" && it.module in setOf(selected.adapter, "${selected.adapter}-android")
            }
            check(sdk.isNotEmpty() && sdk.all { it.version == stagedSdkVersion }) {
                "Published Guava check did not select the expected staged SDK adapter"
            }
            val guava = modules.filter { it.group == "com.google.guava" && it.module == "guava" }.map { it.version }.toSet()
            check(guava.all { it == publishedGuavaVersion } && (!selected.guavaRequired || guava == setOf(publishedGuavaVersion))) {
                "Published Guava check selected an unpatched or missing required Guava version"
            }
            // LiteRT implementation dependencies may correctly be absent from its
            // API graph; ML Kit's public dependency exposes Guava and must be patched.
            logger.lifecycle(
                "publishedGuava adapter=${selected.adapter} usage=${selected.usage} " +
                    "sdk=${sdk.map { "${it.module}:${it.version}" }.sorted().joinToString(",")} " +
                    "guava=${guava.singleOrNull() ?: "absent"}",
            )
        }
    }
}
