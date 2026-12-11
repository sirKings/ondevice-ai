import org.gradle.api.GradleException
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.jvm.tasks.Jar
import java.net.URI

// Deliberate library allowlist: samples and standalone validation applications are not publications.
val libraryDescriptions =
    linkedMapOf(
        ":core" to "Provider contracts and safe inference results for Kotlin Multiplatform.",
        ":routing" to "Explicit local and authorized remote inference routing policies.",
        ":runtime" to "Streaming inference execution and application-wide initialization.",
        ":testkit" to "Reusable provider fixtures for applications testing inference integrations.",
        ":adapter-apple" to "Kotlin integration contracts for Apple system inference.",
        ":adapter-gemini" to "Gemini inference through an application-owned authenticated HTTPS proxy.",
        ":adapter-gemini-firebase" to "Optional Android Firebase AI integration for Gemini.",
        ":adapter-mlkit" to "Optional Android ML Kit system-model integration.",
        ":model-management" to "Verified application-managed model download and installation.",
        ":local-resources" to "Declared local-model memory reservations and execution admission.",
        ":adapter-litert" to "Lifecycle-managed downloaded-model inference through LiteRT-LM.",
        ":apple-bindings" to "Kotlin callback bindings and the source-checkout Apple framework aggregate.",
        ":structured-output" to "Schema validation, bounded JSON syntax repair and structured generation.",
        ":sessions" to "Canonical chat sessions, rolling context selection and explicit local compression.",
        ":session-storage-sqldelight" to "Optional SQLDelight persistence for canonical chat sessions.",
        ":retrieval" to "Local document indexing, semantic retrieval and bounded retrieval context.",
        ":retrieval-storage-sqldelight" to "Optional SQLite vector persistence through SQLDelight.",
        ":embedding-tokenizer" to "Versioned WordPiece tokenization for local embedding models.",
        ":adapter-onnx" to "Lifecycle-managed local ONNX embedding inference.",
        ":adapter-apple-ios" to "Native iOS Foundation Models and Private Cloud Compute bindings for Kotlin applications.",
        ":adapter-onnx-ios" to "Native iOS CPU ONNX Runtime bindings for Kotlin applications.",
        ":adapter-litert-ios" to "Native iOS CPU LiteRT-LM bindings for Kotlin applications.",
    )

// The root build has the Kotlin plugin on its typed script classpath. Share this one
// allowlist so its source-JAR configuration cannot accidentally include sample apps.
rootProject.extra["libraryPublicationPaths"] = libraryDescriptions.keys.toList()

val metadataKeys =
    listOf(
        "release.projectUrl",
        "release.scmUrl",
        "release.scmConnection",
        "release.scmDeveloperConnection",
        "release.developerId",
        "release.developerName",
        "release.developerUrl",
        "release.developerEmail",
        "release.metadataApproved",
        "release.namespaceConfirmed",
    )
val releaseMetadata =
    metadataKeys.associateWith {
        providers
            .gradleProperty(it)
            .orNull
            ?.trim()
            ?.takeIf(String::isNotEmpty)
    }
val stagedGroup = rootProject.group.toString()
val stagedVersion = rootProject.version.toString()
val stagingRelativePath = providers.gradleProperty("release.stagingDirectory").getOrElse("build/maven-staging")
check(
    stagingRelativePath.startsWith("build/") &&
        stagingRelativePath.split('/').all { it.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*")) && it != ".." },
) { "Staging must use a safe project-relative path below build/" }
val stagingDirectory =
    rootProject.layout.projectDirectory
        .dir(stagingRelativePath)
        .asFile.canonicalFile
check(
    stagingDirectory.toPath().startsWith(
        rootProject.layout.buildDirectory
            .get()
            .asFile.canonicalFile
            .toPath(),
    ),
) {
    "Staging must remain below the repository build directory"
}
val stagingUri = stagingDirectory.toURI()

fun approvedHttps(value: String?): Boolean =
    value != null &&
        runCatching {
            val uri = URI(value)
            uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null
        }.getOrDefault(false)

tasks.register("validateReleaseMetadata") {
    group = "publishing"
    description = "Checks owner-approved public metadata; does not publish, sign or verify namespace ownership."
    inputs.properties(releaseMetadata.mapValues { it.value.orEmpty() })
    inputs.property("publicationGroup", stagedGroup)
    inputs.property("publicationVersion", stagedVersion)
    doLast {
        val missing = mutableListOf<String>()
        for (key in listOf("release.projectUrl", "release.scmUrl")) {
            if (!approvedHttps(releaseMetadata[key])) missing += "$key (public HTTPS URL without credentials/query)"
        }
        val connection = releaseMetadata["release.scmConnection"]
        if (connection == null || !connection.startsWith("scm:git:") || !approvedHttps(connection.removePrefix("scm:git:"))) {
            missing += "release.scmConnection (scm:git:https://...)"
        }
        for (key in listOf("release.developerId", "release.developerName")) {
            if (releaseMetadata[key].isNullOrBlank() || releaseMetadata[key]!!.any(Char::isISOControl)) missing += key
        }
        releaseMetadata["release.developerUrl"]?.let {
            if (!approvedHttps(it)) missing += "release.developerUrl (public HTTPS URL)"
        }
        if (releaseMetadata["release.metadataApproved"] != "true") missing += "release.metadataApproved=true"
        if (releaseMetadata["release.namespaceConfirmed"] != "true") missing += "release.namespaceConfirmed=true"
        if (stagedGroup == "unspecified" || stagedGroup.isBlank()) missing += "an explicitly owned publication group"
        if (stagedVersion == "unspecified" || stagedVersion.endsWith("-SNAPSHOT", ignoreCase = true)) {
            missing += "a deliberately selected non-SNAPSHOT release version"
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Public-release metadata is incomplete: ${missing.joinToString("; ")}. " +
                    "Credential-free stageLibraries remains available with provisional coordinates. " +
                    "See docs/releases/local-publishing.md.",
            )
        }
        logger.lifecycle(
            "Release metadata is structurally complete; ownership, security reporting and candidate verification still require review.",
        )
    }
}

val stageLibraries =
    tasks.register("stageLibraries") {
        group = "publishing"
        description = "Stages every generated publication of the ${libraryDescriptions.size} library modules locally; no remote upload."
    }

tasks.register("libraryPublicationInventory") {
    group = "publishing"
    description = "Lists generated library publication names without building or publishing artifacts."
    doLast {
        libraryDescriptions.keys.forEach { path ->
            val library = project(path)
            check(library.plugins.hasPlugin("org.jetbrains.kotlin.multiplatform")) { "$path must remain a KMP library" }
            val publications =
                library.extensions
                    .getByType<PublishingExtension>()
                    .publications
                    .withType<MavenPublication>()
            check(publications.isNotEmpty()) { "$path has no generated Maven publications" }
            logger.lifecycle("$path: ${publications.map { it.name }.sorted().joinToString()}")
        }
    }
}

libraryDescriptions.forEach { (path, moduleDescription) ->
    val library = project(path)
    check(!path.startsWith(":sample"))
    library.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        library.pluginManager.apply("maven-publish")
        library.tasks.withType<Jar>().configureEach {
            from(rootProject.layout.projectDirectory.file("LICENSE")) {
                into("META-INF")
                // The JVM output may already contain the same generated resource.
                // Limit deduplication to this license copy; never suppress class duplicates.
                duplicatesStrategy = DuplicatesStrategy.EXCLUDE
            }
        }
        library.extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "localStaging"
                    url = stagingUri
                }
            }
            publications.withType<MavenPublication>().configureEach {
                // Native KLIBs do not promise common resource packaging. Retain the
                // unchanged project license alongside every real published variant.
                artifact(
                    rootProject.layout.projectDirectory
                        .file("LICENSE")
                        .asFile,
                ) {
                    classifier = "license"
                    extension = "txt"
                }
                pom {
                    name.set("OnDevice AI ${library.name}")
                    description.set(moduleDescription)
                    licenses {
                        license {
                            name.set("The Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                            distribution.set("repo")
                        }
                    }
                    releaseMetadata["release.projectUrl"]?.let { url.set(it) }
                    if (listOf("release.scmUrl", "release.scmConnection", "release.scmDeveloperConnection").any {
                            releaseMetadata[it] !=
                                null
                        }
                    ) {
                        scm {
                            releaseMetadata["release.scmUrl"]?.let { url.set(it) }
                            releaseMetadata["release.scmConnection"]?.let { connection.set(it) }
                            releaseMetadata["release.scmDeveloperConnection"]?.let { developerConnection.set(it) }
                        }
                    }
                    if (listOf("release.developerId", "release.developerName", "release.developerUrl", "release.developerEmail").any {
                            releaseMetadata[it] !=
                                null
                        }
                    ) {
                        developers {
                            developer {
                                releaseMetadata["release.developerId"]?.let { id.set(it) }
                                releaseMetadata["release.developerName"]?.let { name.set(it) }
                                releaseMetadata["release.developerUrl"]?.let { url.set(it) }
                                releaseMetadata["release.developerEmail"]?.let { email.set(it) }
                            }
                        }
                    }
                }
            }
        }
        library.tasks.withType<PublishToMavenRepository>().configureEach {
            // No remote publishing has been authorized or configured by this convention.
            doFirst {
                check(repository.name == "localStaging" && repository.url == stagingUri) {
                    "Only the repository-owned local staging destination is enabled."
                }
            }
        }
        stageLibraries.configure {
            dependsOn(library.tasks.withType<PublishToMavenRepository>().matching { it.repository.name == "localStaging" })
        }
    }
}

if (providers.gradleProperty("release.documentation").orNull == "true") {
    rootProject.extra["documentedLibraryPaths"] = libraryDescriptions.keys.toList()
    apply(from = rootProject.layout.projectDirectory.file("gradle/documentation.gradle"))
}
