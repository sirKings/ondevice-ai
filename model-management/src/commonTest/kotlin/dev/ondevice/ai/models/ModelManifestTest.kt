package dev.ondevice.ai.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class ModelManifestTest {
    @Test
    fun trustedManifestAcceptsHttpsAndSignedQueryWithoutPrintingIt() {
        val manifest = modelManifest(source = "https://models.example/model?signature=private-token")
        assertEquals("models.example", manifest.url.host)
        assertFalse(manifest.toString().contains("private-token"))
        assertFalse(manifest.toString().contains("https://"))
    }

    @Test
    fun unsafeSourcesAreRejectedWithoutEchoingTheirContents() {
        for (source in listOf(
            "http://models.example/private-token",
            "file:///private-token",
            "ftp://models.example/private-token",
            "https://user:private-token@models.example/model",
            "https://@models.example/model",
            "https://models.example/model#private-token",
            "https://models.example/model\nprivate-token",
            "not-a-url-private-token",
        )) {
            val failure = assertFailsWith<IllegalArgumentException> { modelManifest(source = source) }
            assertFalse(failure.message.orEmpty().contains("private-token"))
        }
    }

    @Test
    fun identitiesAndRevisionsCannotTraversePaths() {
        for (value in listOf("", ".", "..", "../model", "a/b", "a\\b", "a\u0000b", "a".repeat(65))) {
            assertFailsWith<IllegalArgumentException> { modelManifest(id = value) }
            assertFailsWith<IllegalArgumentException> { modelManifest(revision = value) }
        }
    }

    @Test
    fun digestSizeAndLicenseMustBeDeclared() {
        assertFailsWith<IllegalArgumentException> { modelManifest(size = 0) }
        assertFailsWith<IllegalArgumentException> { modelManifest(size = -1) }
        assertFailsWith<IllegalArgumentException> { modelManifest(digest = "0".repeat(63)) }
        assertFailsWith<IllegalArgumentException> { modelManifest(digest = "A".repeat(64)) }
        assertFailsWith<IllegalArgumentException> { modelManifest(license = " ") }
    }

    @Test
    fun manifestComponentsHaveUnambiguousFileKeys() {
        val first = modelManifest(id = "a-b", revision = "c")
        val second = modelManifest(id = "a", revision = "b-c")
        assertNotEquals(first.fileName, second.fileName)
        assertEquals(modelManifest().fileName, modelManifest().fileName)
    }

    @Test
    fun identitiesRemainDistinctOnCaseInsensitiveFileSystems() {
        val original = modelManifest(id = "Model", revision = "V1").fileName.lowercase()
        assertNotEquals(original, modelManifest(id = "model", revision = "V1").fileName.lowercase())
        assertNotEquals(original, modelManifest(id = "Model", revision = "v1").fileName.lowercase())
    }
}

internal fun modelManifest(
    id: String = "local-model",
    revision: String = "v1",
    source: String = "https://models.example/model",
    size: Long = 4,
    digest: String = "0".repeat(64),
    license: String = "Apache-2.0",
): ModelManifest = ModelManifest(id, revision, source, size, digest, license)
