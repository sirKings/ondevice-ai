import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import org.gradle.api.Named
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ComponentSelector
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentSelector
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.ResolvedVariantResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.AttributeContainer
import org.gradle.maven.MavenModule
import org.gradle.maven.MavenPomArtifact
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

// Applied after publishing.gradle.kts. This inventory resolves only the explicit
// production configurations below; it never enables global locking/verification.
val inventoryLibraryPaths =
    (rootProject.extra["libraryPublicationPaths"] as List<*>)
        .map {
            check(it is String && it.startsWith(":") && !it.startsWith(":sample"))
            it
        }.sorted()
check(inventoryLibraryPaths.isNotEmpty() && inventoryLibraryPaths.distinct() == inventoryLibraryPaths)

data class InventorySelection(
    val projectPath: String,
    val target: String,
    val role: String,
    val configuration: String?,
    val candidates: List<String>,
)

fun inventorySafe(value: String): String {
    check(value.length <= 4096 && value.none(Char::isISOControl)) { "Unsupported dependency metadata string" }
    check(
        !value.contains("://") &&
            !value.contains("/Users/") &&
            !value.contains("/home/") &&
            !Regex("[A-Za-z]:[\\\\/]").containsMatchIn(value) &&
            !value.startsWith("/"),
    ) {
        "Dependency metadata must not contain URLs or absolute paths"
    }
    return value
}

fun inventoryJson(value: Any?): String =
    when (value) {
        null -> "null"
        is String ->
            buildString {
                append('"')
                value.forEach { character ->
                    when (character) {
                        '"' -> append("\\\"")
                        '\\' -> append("\\\\")
                        '\n' -> append("\\n")
                        '\r' -> append("\\r")
                        '\t' -> append("\\t")
                        else -> if (character.code < 32) append("\\u%04x".format(character.code)) else append(character)
                    }
                }
                append('"')
            }
        is Boolean, is Int, is Long -> value.toString()
        is Map<*, *> ->
            value.entries.sortedBy { it.key as String }.joinToString(",", "{", "}") {
                inventoryJson(it.key as String) + ":" + inventoryJson(it.value)
            }
        is Iterable<*> -> value.joinToString(",", "[", "]") { inventoryJson(it) }
        else -> throw GradleException("Unsupported dependency inventory value")
    }

fun inventoryAttributes(attributes: AttributeContainer): Map<String, Any?> =
    attributes.keySet().sortedBy { it.name }.associate { attribute ->
        @Suppress("UNCHECKED_CAST")
        val value = attributes.getAttribute(attribute as Attribute<Any>)
        val normalized =
            when (value) {
                null -> null
                is Named -> inventorySafe(value.name)
                is String -> inventorySafe(value)
                is Boolean -> value
                is Number -> inventorySafe(value.toString())
                is Enum<*> -> inventorySafe(value.name)
                else -> throw GradleException("Unsupported dependency attribute type")
            }
        inventorySafe(attribute.name) to normalized
    }

fun inventoryComponent(identifier: ComponentIdentifier): Map<String, Any?> =
    when (identifier) {
        is ModuleComponentIdentifier ->
            mapOf(
                "id" to "maven:${inventorySafe(identifier.group)}:${inventorySafe(identifier.module)}:${inventorySafe(identifier.version)}",
                "kind" to "external_module",
                "group" to identifier.group,
                "name" to identifier.module,
                "version" to identifier.version,
            )
        is ProjectComponentIdentifier -> {
            check(identifier.build.buildPath == ":") { "Included-build components are outside SDK inventory scope" }
            mapOf("id" to "project:${inventorySafe(identifier.projectPath)}", "kind" to "project", "projectPath" to identifier.projectPath)
        }
        else -> throw GradleException("Unsupported dependency component identity")
    }

fun inventoryComponentId(identifier: ComponentIdentifier): String = inventoryComponent(identifier).getValue("id") as String

fun inventoryVariant(variant: ResolvedVariantResult): Map<String, Any?> =
    mapOf(
        "name" to inventorySafe(variant.displayName),
        "attributes" to inventoryAttributes(variant.attributes),
        "capabilities" to
            variant.capabilities
                .map {
                    mapOf(
                        "group" to inventorySafe(it.group),
                        "name" to inventorySafe(it.name),
                        "version" to it.version?.let(::inventorySafe),
                    )
                }.sortedBy(::inventoryJson),
    )

fun inventoryRequested(selector: ComponentSelector): Map<String, Any?> =
    when (selector) {
        is ModuleComponentSelector ->
            mapOf(
                "kind" to "module",
                "group" to inventorySafe(selector.group),
                "name" to inventorySafe(selector.module),
                "version" to inventorySafe(selector.version),
                "versionConstraint" to
                    mapOf(
                        "required" to inventorySafe(selector.versionConstraint.requiredVersion),
                        "preferred" to inventorySafe(selector.versionConstraint.preferredVersion),
                        "strict" to inventorySafe(selector.versionConstraint.strictVersion),
                        "rejected" to
                            selector.versionConstraint.rejectedVersions
                                .map(::inventorySafe)
                                .sorted(),
                    ),
            )
        is ProjectComponentSelector -> {
            check(selector.buildPath == ":") { "Included-build requests are outside SDK inventory scope" }
            mapOf("kind" to "project", "projectPath" to inventorySafe(selector.projectPath))
        }
        else -> throw GradleException("Unsupported dependency request identity")
    }

fun inventorySelections(library: Project): List<InventorySelection> =
    buildList {
        fun select(
            target: String,
            role: String,
            candidates: List<String>,
        ) {
            val selected = candidates.firstOrNull { library.configurations.findByName(it)?.isCanBeResolved == true }
            add(InventorySelection(library.path, target, role, selected, candidates))
        }
        select("common", "metadata_compile_fallback", listOf("commonMainResolvableDependenciesMetadata", "metadataCompileClasspath"))
        if (library.configurations.findByName("jvmApiElements") != null) {
            select("jvm", "compile", listOf("jvmCompileClasspath"))
            select("jvm", "runtime", listOf("jvmRuntimeClasspath"))
        }
        if (library.plugins.hasPlugin("com.android.kotlin.multiplatform.library")) {
            select("android", "compile", listOf("androidMainCompileClasspath", "androidCompileClasspath"))
            select("android", "runtime", listOf("androidMainRuntimeClasspath", "androidRuntimeClasspath"))
        }
        for (target in listOf("iosArm64", "iosSimulatorArm64")) {
            if (library.configurations.findByName("${target}ApiElements") != null) {
                select(target, "native_compile_fallback", listOf("${target}CompileKlibraries"))
            }
        }
    }

fun inventoryCoverage(selection: InventorySelection): Map<String, Any?> =
    mapOf(
        "project" to selection.projectPath,
        "target" to selection.target,
        "role" to selection.role,
        "configuration" to selection.configuration,
        "candidates" to selection.candidates,
        "status" to if (selection.configuration == null) "MISSING_CONFIGURATION" else "SELECTED",
    )

fun inventoryDigest(
    file: File,
    maximumBytes: Long = 1_073_741_824,
): Map<String, Any?> {
    check(file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() <= maximumBytes) { "Invalid dependency artifact input" }
    val beforeSize = file.length()
    val beforeModified = file.lastModified()
    val digest = MessageDigest.getInstance("SHA-256")
    var count = 0L
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(65_536)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            count += read
            check(count <= maximumBytes) { "Dependency artifact exceeds its bound" }
            digest.update(buffer, 0, read)
        }
    }
    check(count == beforeSize && file.length() == beforeSize && file.lastModified() == beforeModified) {
        "Dependency artifact changed during hashing"
    }
    return mapOf("sizeBytes" to count, "sha256" to digest.digest().joinToString("") { "%02x".format(it) })
}

fun inventoryWrite(
    file: File,
    contents: ByteArray,
) {
    Files.createDirectories(file.parentFile.toPath())
    check(!Files.isSymbolicLink(file.toPath())) { "Inventory destination must not be a symlink" }
    val staging = Files.createTempFile(file.parentFile.toPath(), ".inventory-", ".tmp")
    try {
        Files.write(staging, contents)
        Files.move(staging, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(staging)
    }
}

val inventoryDirectory = rootProject.layout.buildDirectory.dir("release-dependencies")
val inventoryScope =
    mapOf(
        "libraryProjects" to inventoryLibraryPaths,
        "included" to
            listOf(
                "selected_production_common_metadata",
                "main_jvm_compile_and_runtime",
                "main_android_compile_and_runtime",
                "main_ios_compile_klibraries",
            ),
        "excluded" to
            listOf(
                "samples",
                "tests_and_test_fixtures",
                "build_plugins_and_compiler_tooling",
                "kotlin_native_distribution_and_cinterop_system_libraries",
                "swift_package_binaries",
                "downloaded_model_weights",
                "remote_services",
            ),
        "nativeAndCommonRuntimeCoverage" to "compile_fallback_only_no_separate_runtime_configuration",
        "artifactScope" to
            "external_module_artifacts_in_selected_configurations_only_project_edges_retained_without_building_project_artifacts",
        "pomProvenance" to "gradle_maven_artifact_resolution_query_repository_origin_not_exposed",
        "lockingAndVerificationMetadataEnabled" to false,
    )

tasks.register("dependencyInventoryConfigurations") {
    group = "verification"
    description = "Writes deterministic selected/configuration discovery metadata without resolving dependencies."
    outputs.upToDateWhen { false }
    notCompatibleWithConfigurationCache("Inspects the current configured SDK project model explicitly.")
    doLast {
        val libraries = inventoryLibraryPaths.map { rootProject.project(it) }
        val selections = libraries.flatMap(::inventorySelections)
        val report =
            mapOf(
                "schemaVersion" to 1,
                "kind" to "sdk_dependency_configuration_discovery",
                "scope" to inventoryScope,
                "coverage" to selections.map(::inventoryCoverage).sortedBy(::inventoryJson),
                "configurations" to
                    libraries
                        .flatMap { library ->
                            library.configurations.filter { it.isCanBeResolved }.map { configuration ->
                                mapOf(
                                    "project" to library.path,
                                    "name" to configuration.name,
                                    "attributes" to inventoryAttributes(configuration.attributes),
                                    "selected" to
                                        selections.any { it.projectPath == library.path && it.configuration == configuration.name },
                                )
                            }
                        }.sortedBy(::inventoryJson),
            )
        inventoryWrite(inventoryDirectory.get().file("configurations.json").asFile, (inventoryJson(report) + "\n").toByteArray())
        logger.lifecycle("Wrote SDK dependency configuration discovery to build/release-dependencies/configurations.json")
    }
}

fun inventoryFragment(
    library: Project,
    directory: File,
): Map<String, Any?> {
    val selections = inventorySelections(library)
    val graphs = mutableListOf<Map<String, Any?>>()
    val failures = mutableListOf<Map<String, Any?>>()
    val modules = sortedMapOf<String, ModuleComponentIdentifier>()
    val externalComponents = sortedMapOf<String, MutableMap<String, Any?>>()
    val digestCache = mutableMapOf<File, Map<String, Any?>>()
    for (selection in selections) {
        val graphId = "${selection.projectPath}|${selection.target}|${selection.role}"
        val configurationName = selection.configuration
        if (configurationName == null) {
            failures += mapOf("graphId" to graphId, "reason" to "MISSING_CONFIGURATION")
            continue
        }
        check(selection.projectPath == library.path)
        val configuration: Configuration = library.configurations.getByName(configurationName)
        var stage = "RESOLUTION_RESULT"
        try {
            val result = configuration.incoming.resolutionResult
            stage = "ROOT_COMPONENT"
            val root = result.rootComponent.get()
            stage = "ROOT_COMPONENT_IDENTITY"
            val rootId = inventoryComponentId(root.id)
            stage = "UNRESOLVED_EDGES"
            val unresolved = result.allDependencies.filterIsInstance<UnresolvedDependencyResult>()
            if (unresolved.isNotEmpty()) {
                failures += mapOf("graphId" to graphId, "reason" to "UNRESOLVED_DEPENDENCY", "count" to unresolved.size)
                continue
            }
            stage = "DIRECT_DEPENDENCIES"
            val dependencies = result.allDependencies.filterIsInstance<ResolvedDependencyResult>()
            val direct =
                dependencies
                    .filter { it.from.id == root.id && !it.isConstraint }
                    .map {
                        inventoryComponentId(
                            it.selected.id,
                        )
                    }.toSet()
            stage = "COMPONENTS_AND_VARIANTS"
            val components =
                result.allComponents
                    .map { component ->
                        val identity = inventoryComponent(component.id)
                        val id = identity.getValue("id") as String
                        if (component.id is ModuleComponentIdentifier) {
                            modules[id] = component.id as ModuleComponentIdentifier
                            externalComponents.putIfAbsent(id, identity.toMutableMap())
                        }
                        identity +
                            mapOf(
                                "direct" to (id in direct),
                                "variants" to
                                    component.variants
                                        .map(::inventoryVariant)
                                        .distinct()
                                        .sortedBy(::inventoryJson),
                            )
                    }.sortedBy { it.getValue("id") as String }
            stage = "ROOT_COMPONENT_MEMBERSHIP"
            val knownIds = components.map { it.getValue("id") as String }.toSet()
            check(rootId in knownIds)
            stage = "EDGES_AND_VARIANTS"
            val edges =
                dependencies
                    .map { dependency ->
                        val from = inventoryComponentId(dependency.from.id)
                        val to = inventoryComponentId(dependency.selected.id)
                        check(from in knownIds && to in knownIds)
                        mapOf(
                            "from" to from,
                            "to" to to,
                            "direct" to (from == rootId),
                            "constraint" to dependency.isConstraint,
                            "requested" to inventoryRequested(dependency.requested),
                            "selectedVariant" to inventoryVariant(dependency.resolvedVariant),
                        )
                    }.distinct()
                    .sortedBy(::inventoryJson)
            stage = "EXTERNAL_ARTIFACTS"
            val artifacts =
                configuration.incoming
                    .artifactView {
                        componentFilter { it is ModuleComponentIdentifier }
                    }.artifacts.artifacts
                    .map { artifact ->
                        val id = inventoryComponentId(artifact.id.componentIdentifier)
                        check(id in knownIds)
                        val extension = artifact.file.extension.lowercase()
                        check(extension.matches(Regex("[a-z0-9]{1,16}")))
                        val digest = digestCache.getOrPut(artifact.file) { inventoryDigest(artifact.file) }
                        mapOf("componentId" to id, "type" to extension, "variant" to inventoryVariant(artifact.variant)) + digest
                    }.distinct()
                    .sortedBy(::inventoryJson)
            stage = "CONFIGURATION_ATTRIBUTES"
            graphs +=
                mapOf(
                    "id" to graphId,
                    "project" to selection.projectPath,
                    "target" to selection.target,
                    "configuration" to configurationName,
                    "role" to selection.role,
                    "attributes" to inventoryAttributes(configuration.attributes),
                    "rootComponentId" to rootId,
                    "components" to components,
                    "edges" to edges,
                    "artifacts" to artifacts,
                )
        } catch (failure: Exception) {
            failures +=
                mapOf(
                    "graphId" to graphId,
                    "reason" to "GRAPH_OR_ARTIFACT_RESOLUTION_FAILED",
                    "stage" to stage,
                    "exceptionClass" to failure.javaClass.name,
                    "causeClass" to failure.cause?.javaClass?.name,
                )
        }
    }
    val pomDirectory = File(directory, "poms")
    val pomResults = mutableMapOf<String, Map<String, Any?>>()
    if (modules.isNotEmpty()) {
        try {
            val query =
                library.dependencies
                    .createArtifactResolutionQuery()
                    .forComponents(modules.values)
                    .withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java)
                    .execute()
            for (component in query.resolvedComponents) {
                val id = inventoryComponentId(component.id)
                val artifacts = component.getArtifacts(MavenPomArtifact::class.java).filterIsInstance<ResolvedArtifactResult>()
                if (artifacts.size != 1) continue
                try {
                    val file = artifacts.single().file
                    val digest = inventoryDigest(file, 1_048_576)
                    val raw = file.readBytes()
                    check(
                        raw.size.toLong() == digest["sizeBytes"] &&
                            MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) } == digest["sha256"],
                    )
                    val uppercase = raw.toString(Charsets.UTF_8).uppercase()
                    check(!uppercase.contains("<!DOCTYPE") && !uppercase.contains("<!ENTITY"))
                    val relative = "poms/${digest.getValue("sha256")}.pom"
                    inventoryWrite(File(pomDirectory.parentFile, relative), raw)
                    pomResults[id] =
                        mapOf(
                            "status" to "RESOLVED",
                            "relativePath" to relative,
                            "source" to "gradle_maven_artifact_resolution_query",
                        ) +
                        digest
                } catch (_: Exception) {
                    pomResults[id] = mapOf("status" to "UNAVAILABLE", "reason" to "INVALID_OR_UNBOUNDED_POM")
                }
            }
        } catch (_: Exception) {
            // Missing cached POMs do not silently become license/metadata evidence.
        }
    }
    for ((id, component) in externalComponents) {
        component["pom"] = pomResults[id] ?: mapOf("status" to "UNAVAILABLE", "reason" to "NOT_AVAILABLE_TO_GRADLE")
    }
    return mapOf(
        "schemaVersion" to 1,
        "kind" to "sdk_dependency_inventory_fragment",
        "projectPath" to library.path,
        "status" to if (failures.isEmpty()) "RESOLVED" else "FAILED",
        "coverage" to selections.map(::inventoryCoverage).sortedBy(::inventoryJson),
        "graphs" to graphs.sortedBy { it.getValue("id") as String },
        "components" to externalComponents.values.toList(),
        "failures" to failures.sortedBy(::inventoryJson),
    )
}

// Resolving another project's configuration from a root task is illegal in
// Gradle 9. Each owner task resolves only its own configured production graphs.
val inventoryFragmentTasks =
    inventoryLibraryPaths.map { path ->
        val library = rootProject.project(path)
        val fragmentFile = inventoryDirectory.map { it.file("fragments/${library.name}.json") }
        library.tasks.register("dependencyInventoryFragment") {
            group = "verification"
            description = "Resolves this library's selected production dependency graphs without building project artifacts."
            outputs.file(fragmentFile)
            outputs.upToDateWhen { false }
            notCompatibleWithConfigurationCache("Traverses this project's current resolution results explicitly.")
            doLast {
                val fragment = inventoryFragment(library, inventoryDirectory.get().asFile)
                inventoryWrite(fragmentFile.get().asFile, (inventoryJson(fragment) + "\n").toByteArray())
                // Aggregate even failed fragments so the final report cannot retain
                // an older successful result after a current resolution failure.
            }
        }
    }

tasks.register("dependencyInventory") {
    group = "verification"
    description = "Aggregates owner-resolved production SDK graphs, variants, external artifact hashes and POM provenance."
    dependsOn(inventoryFragmentTasks)
    outputs.file(inventoryDirectory.map { it.file("inventory.json") })
    outputs.upToDateWhen { false }
    notCompatibleWithConfigurationCache("Collects deterministic fragments from current project-owner resolution tasks.")
    doLast {
        val coverage = mutableListOf<Any?>()
        val graphs = mutableListOf<Map<String, Any?>>()
        val failures = mutableListOf<Map<String, Any?>>()
        val externalComponents = sortedMapOf<String, MutableMap<String, Any?>>()
        for (path in inventoryLibraryPaths) {
            val library = rootProject.project(path)
            try {
                val file = inventoryDirectory.get().file("fragments/${library.name}.json").asFile
                check(file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() <= 67_108_864)
                val parsed = JsonSlurper().parse(file, "UTF-8")
                check(parsed is Map<*, *> && parsed["schemaVersion"] == 1 && parsed["projectPath"] == path)
                @Suppress("UNCHECKED_CAST")
                val fragment = parsed as Map<String, Any?>
                coverage.addAll(fragment.getValue("coverage") as List<*>)
                @Suppress("UNCHECKED_CAST")
                graphs.addAll(fragment.getValue("graphs") as List<Map<String, Any?>>)
                @Suppress("UNCHECKED_CAST")
                failures.addAll(fragment.getValue("failures") as List<Map<String, Any?>>)
                @Suppress("UNCHECKED_CAST")
                val components = fragment.getValue("components") as List<Map<String, Any?>>
                for (component in components) {
                    val id = component.getValue("id") as String
                    val previous = externalComponents[id]
                    if (previous == null) {
                        externalComponents[id] = component.toMutableMap()
                        continue
                    }
                    check(component - "pom" == previous - "pom")
                    @Suppress("UNCHECKED_CAST")
                    val currentPom = component.getValue("pom") as Map<String, Any?>

                    @Suppress("UNCHECKED_CAST")
                    val previousPom = previous.getValue("pom") as Map<String, Any?>
                    if (currentPom["status"] == "RESOLVED" && previousPom["status"] == "RESOLVED") {
                        check(currentPom == previousPom)
                    } else if (currentPom["status"] == "RESOLVED" ||
                        (previousPom["status"] != "RESOLVED" && inventoryJson(currentPom) < inventoryJson(previousPom))
                    ) {
                        previous["pom"] = currentPom
                    }
                }
            } catch (failure: Exception) {
                failures +=
                    mapOf("project" to path, "reason" to "FRAGMENT_INVALID_OR_INCONSISTENT", "exceptionClass" to failure.javaClass.name)
            }
        }
        val report =
            mapOf(
                "schemaVersion" to 1,
                "kind" to "resolved_sdk_production_dependency_inventory",
                "status" to if (failures.isEmpty()) "RESOLVED" else "FAILED",
                "toolchain" to mapOf("gradle" to gradle.gradleVersion),
                "project" to
                    mapOf("name" to rootProject.name, "group" to rootProject.group.toString(), "version" to rootProject.version.toString()),
                "scope" to inventoryScope,
                "coverage" to coverage.sortedBy(::inventoryJson),
                "graphs" to graphs.sortedBy { it.getValue("id") as String },
                "components" to externalComponents.values.toList(),
                "failures" to failures.sortedBy(::inventoryJson),
            )
        inventoryWrite(inventoryDirectory.get().file("inventory.json").asFile, (inventoryJson(report) + "\n").toByteArray())
        if (failures.isNotEmpty()) {
            throw GradleException(
                "SDK dependency inventory has unresolved selected graphs; see build/release-dependencies/inventory.json (sanitized reason codes only).",
            )
        }
        logger.lifecycle("Wrote resolved SDK dependency inventory to build/release-dependencies/inventory.json")
    }
}
