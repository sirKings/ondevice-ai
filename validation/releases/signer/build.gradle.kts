import groovy.json.JsonSlurper
import org.gradle.plugins.signing.Sign
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

plugins {
    signing
}

// Caller contract: use the pinned wrapper, a fresh GRADLE_USER_HOME and external
// --project-cache-dir, prewarm `help` without credentials, clear JVM option/init
// injection variables, and pass --offline --no-daemon --no-configuration-cache
// --no-build-cache --no-watch-fs. Never publish Gradle caches, logs or heap dumps.
// Only this core-plugin build runs with signing secrets, never application code.

fun requirePublic(condition: Boolean, classification: String) {
    if (!condition) throw GradleException(classification)
}

fun noLinks(path: Path) {
    val absolute = path.toAbsolutePath().normalize()
    var parent: Path? = absolute
    while (parent != null) {
        requirePublic(!Files.isSymbolicLink(parent), "signer_symlink_path_rejected")
        parent = parent.parent
    }
}

data class FileIdentity(val key: Any?, val size: Long, val modified: Any, val links: Any?)

fun identity(path: Path): FileIdentity {
    val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    requirePublic(attributes.isRegularFile, "signer_regular_file_required")
    val links = Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS)
    requirePublic((links as? Number)?.toLong() == 1L, "signer_hardlink_rejected")
    return FileIdentity(attributes.fileKey(), attributes.size(), attributes.lastModifiedTime(), links)
}

data class BoundFile(val path: Path, val size: Long, val sha256: String, val raw: ByteArray?)

fun inspectFile(path: Path, maximum: Long, collect: Boolean = false): BoundFile {
    noLinks(path)
    val before = identity(path)
    requirePublic(before.size in 1..maximum, "signer_file_size_bound_exceeded")
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteBuffer.allocate(64 * 1024)
    val bytes = if (collect) java.io.ByteArrayOutputStream() else null
    var total = 0L
    Files.newByteChannel(path, setOf<OpenOption>(READ, NOFOLLOW_LINKS)).use { channel ->
        while (true) {
            buffer.clear()
            val count = channel.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            total += count
            requirePublic(total <= maximum, "signer_file_size_bound_exceeded")
            digest.update(buffer.array(), 0, count)
            bytes?.write(buffer.array(), 0, count)
        }
    }
    requirePublic(total == before.size && identity(path) == before, "signer_input_changed")
    noLinks(path)
    return BoundFile(path, total, digest.digest().joinToString("") { "%02x".format(it) }, bytes?.toByteArray())
}

fun safeRelative(value: Any?): String {
    requirePublic(value is String, "signer_relative_path_required")
    val text = value as String
    requirePublic(
        text.length in 1..1024 && text.matches(Regex("[A-Za-z0-9_./-]+")) &&
            text.split('/').all { it.isNotEmpty() && it != "." && it != ".." } &&
            !Path.of(text).isAbsolute,
        "signer_unsafe_relative_path",
    )
    return text
}

fun exactSize(value: Any?): Long {
    requirePublic(value is Number && value.toString().matches(Regex("[1-9][0-9]{0,11}")), "signer_invalid_payload_size")
    return (value as Number).toLong()
}

val signingRequested = gradle.startParameter.taskNames.any { it == "signReleaseFiles" || it == ":signReleaseFiles" }

tasks.register<Sign>("signReleaseFiles") {
    group = "publishing"
    description = "Signs only the exact frozen payloads; never uploads or approves a release."
    isRequired = true
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("Signing credentials and signatures must never enter a build cache") { true }

    // The core plugin may realize Sign tasks while configuring `help`. Keep that
    // credential-free prewarm path independent of signing inputs and secrets.
    if (!signingRequested) return@register
    val workspaceValue = providers.gradleProperty("signing.workspace").orNull
    val expectedFingerprint = providers.gradleProperty("signing.expectedFingerprint").orNull
    val expectedManifestHash = providers.gradleProperty("signing.workspaceManifestSha256").orNull
    requirePublic(!workspaceValue.isNullOrBlank(), "signer_workspace_required")
    requirePublic(expectedFingerprint?.matches(Regex("[0-9A-Fa-f]{40}")) == true, "signer_full_fingerprint_required")
    requirePublic(expectedManifestHash?.matches(Regex("[0-9a-f]{64}")) == true, "signer_manifest_binding_required")
    val originalPath = Path.of(workspaceValue!!)
    requirePublic(originalPath.isAbsolute && originalPath.none { it.toString() == ".." }, "signer_absolute_workspace_required")
    val workspace = originalPath.normalize()
    noLinks(workspace)
    requirePublic(Files.isDirectory(workspace, NOFOLLOW_LINKS), "signer_workspace_directory_required")
    val manifest = inspectFile(workspace.resolve("workspace.json"), 12L * 1024 * 1024, collect = true)
    requirePublic(manifest.sha256 == expectedManifestHash, "signer_manifest_digest_mismatch")

    // Python's strict workspace checker approved these exact bytes before this
    // process received secrets. The explicit digest prevents a looser bundled
    // JSON parser from interpreting a substituted/duplicate-key manifest.
    val parsed = JsonSlurper().parse(manifest.raw, "UTF-8")
    requirePublic(parsed is Map<*, *>, "signer_invalid_manifest")
    val document = parsed as Map<*, *>
    requirePublic(
        document["kind"] == "maven-local-signing-workspace" &&
            document["status"] == "prepared-unverified" &&
            document["expectedPrimaryFingerprint"] == expectedFingerprint!!.uppercase(),
        "signer_workspace_identity_mismatch",
    )
    val controls = document["controls"]
    requirePublic(controls is Map<*, *> && controls.isNotEmpty() && controls.values.all { it == false }, "signer_readiness_claim_rejected")
    val payloads = document["payloads"]
    requirePublic(payloads is List<*> && payloads.size in 1..10000, "signer_payload_inventory_required")
    val files = mutableListOf<BoundFile>()
    val signatures = mutableListOf<Path>()
    val unique = mutableSetOf<String>()
    var totalBytes = 0L
    for (value in payloads as List<*>) {
        requirePublic(value is Map<*, *>, "signer_invalid_payload_record")
        val row = value as Map<*, *>
        val path = safeRelative(row["path"])
        val workspacePath = safeRelative(row["workspacePath"])
        val signaturePath = safeRelative(row["signaturePath"])
        requirePublic(
            unique.add(path) && workspacePath == "repository/$path" && signaturePath == "$workspacePath.asc" &&
                path.substringAfterLast('.') !in setOf("asc", "md5", "sha1", "sha256", "sha512"),
            "signer_payload_inventory_mismatch",
        )
        val target = workspace.resolve(workspacePath)
        val signature = workspace.resolve(signaturePath)
        requirePublic(target.startsWith(workspace.resolve("repository")) && signature.startsWith(workspace.resolve("repository")), "signer_payload_outside_repository")
        noLinks(target)
        noLinks(signature)
        requirePublic(!Files.exists(signature, NOFOLLOW_LINKS), "signer_existing_signature_rejected")
        val size = exactSize(row["sizeBytes"])
        val hash = row["sha256"]
        requirePublic(hash is String && hash.matches(Regex("[0-9a-f]{64}")), "signer_payload_digest_required")
        requirePublic(size <= 128L * 1024 * 1024, "signer_payload_size_bound_exceeded")
        val actual = inspectFile(target, size)
        requirePublic(actual.size == size && actual.sha256 == hash, "signer_payload_binding_mismatch")
        totalBytes += size
        requirePublic(totalBytes <= 512L * 1024 * 1024, "signer_total_payload_bound_exceeded")
        files.add(actual)
        signatures.add(signature)
    }
    requirePublic(inspectFile(manifest.path, 12L * 1024 * 1024).sha256 == manifest.sha256, "signer_manifest_changed")

    // No credential value is read until all public input checks above pass.
    val key = System.getenv("MAVEN_SIGNING_KEY")
    val password = System.getenv("MAVEN_SIGNING_PASSWORD")
    requirePublic(!key.isNullOrBlank() && key.length <= 256 * 1024, "signer_private_key_secret_required")
    requirePublic(!password.isNullOrEmpty() && password.length <= 4096, "signer_password_secret_required")
    signing.useInMemoryPgpKeys(key, password)
    sign(*files.map { it.path.toFile() }.toTypedArray())

    doFirst {
        requirePublic(inspectFile(manifest.path, 12L * 1024 * 1024).sha256 == manifest.sha256, "signer_manifest_changed")
        for ((index, file) in files.withIndex()) {
            noLinks(signatures[index])
            requirePublic(!Files.exists(signatures[index], NOFOLLOW_LINKS), "signer_existing_signature_rejected")
            val current = inspectFile(file.path, file.size)
            requirePublic(current.size == file.size && current.sha256 == file.sha256, "signer_payload_binding_mismatch")
        }
    }
    // The caller must run the public-only batch verifier afterwards. Successful
    // Gradle execution alone establishes neither expected full-key identity nor
    // signature completeness, publication authorization or upload readiness.
}
