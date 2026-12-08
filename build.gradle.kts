import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

buildscript {
    // Dokka shares the root Kotlin plugin classloader only in explicit docs mode.
    // Ordinary builds never resolve the documentation toolchain.
    if (providers.gradleProperty("release.documentation").orNull == "true") {
        repositories {
            mavenCentral()
        }
        dependencies {
            classpath("org.jetbrains.dokka:dokka-gradle-plugin:2.3.0")
        }
    }
}

plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.sqldelight) apply false
    alias(libs.plugins.android.multiplatform) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.google.services) apply false
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kover)
}

val publicationGroup = providers.gradleProperty("release.group").getOrElse("dev.ondevice.ai")
val publicationVersion = providers.gradleProperty("release.version").getOrElse("0.1.0-SNAPSHOT")
check(publicationGroup.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,199}"))) { "Invalid publication group" }
check(publicationVersion.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}"))) { "Invalid publication version" }
allprojects {
    group = publicationGroup
    version = publicationVersion
}

apply(from = "gradle/publishing.gradle.kts")
apply(from = "gradle/dependency-inventory.gradle.kts")

val libraryPublicationPaths: List<String> by extra
val nativeSourcePathBase = rootProject.projectDir.canonicalPath
libraryPublicationPaths.forEach { path ->
    val library = project(path)
    library.pluginManager.withPlugin("com.android.kotlin.multiplatform.library") {
        library.extensions.configure<KotlinMultiplatformAndroidComponentsExtension> {
            finalizeDsl { android ->
                // AGP otherwise drops the generated license while merging Java resources.
                android.packaging.resources.excludes
                    .remove("/META-INF/LICENSE")
            }
        }
    }
    library.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        val publicationLicenseResources =
            library.tasks.register<Sync>("preparePublicationLicenseResources") {
                from(rootProject.layout.projectDirectory.file("LICENSE")) { into("META-INF") }
                into(library.layout.buildDirectory.dir("generated/publication-license-resources"))
            }
        library.extensions.configure<KotlinMultiplatformExtension> {
            withSourcesJar()
            sourceSets.named("commonMain") {
                resources.srcDir(publicationLicenseResources)
            }
            targets.withType<KotlinNativeTarget>().configureEach {
                compilations.configureEach {
                    compileTaskProvider.configure {
                        // Native 2.4.21 applies this to serialized and inlinable IR paths.
                        // Keep publisher home/workspace paths out of the staged KLIBs.
                        compilerOptions.freeCompilerArgs.add("-Xklib-relative-path-base=$nativeSourcePathBase")
                    }
                }
            }
        }
    }
}

ktlint {
    kotlinScriptAdditionalPaths {
        include(fileTree("gradle") { include("**/*.gradle.kts") })
    }
}

tasks.named("check") {
    dependsOn(subprojects.map { "${it.path}:check" })
    dependsOn("koverVerify")
}

dependencies {
    kover(project(":core"))
    kover(project(":routing"))
    kover(project(":runtime"))
    kover(project(":apple-bindings"))
    kover(project(":testkit"))
    kover(project(":adapter-apple"))
    kover(project(":adapter-gemini"))
    kover(project(":adapter-gemini-firebase"))
    kover(project(":adapter-mlkit"))
    kover(project(":model-management"))
    kover(project(":local-resources"))
    kover(project(":adapter-litert"))
    kover(project(":structured-output"))
    kover(project(":sessions"))
    kover(project(":session-storage-sqldelight"))
    kover(project(":retrieval"))
    kover(project(":retrieval-storage-sqldelight"))
    kover(project(":embedding-tokenizer"))
    kover(project(":adapter-onnx"))
}

kover {
    reports {
        filters {
            excludes {
                // SQLDelight-generated row and query implementations; the handwritten store remains measured.
                classes("dev.ondevice.ai.sessions.sqldelight.internal.*")
                classes("dev.ondevice.ai.retrieval.sqldelight.internal.*")
            }
        }
        total {
            verify {
                rule {
                    minBound(90)
                }
            }
        }
    }
}
