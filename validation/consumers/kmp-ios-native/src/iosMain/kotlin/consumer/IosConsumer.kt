package consumer

import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.onDevice
import dev.ondevice.ai.apple.privateCloudCompute
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.UnavailableReason
import dev.ondevice.ai.onnx.OnnxEmbeddingModel
import dev.ondevice.ai.onnx.OnnxIosRuntimeNotices
import dev.ondevice.ai.onnx.OnnxModelState
import dev.ondevice.ai.onnx.createIosOnnxEmbeddingProvider
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.EmbeddingPurpose
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.WordPieceVocabulary
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.ByteString.Companion.encodeUtf8
import kotlin.math.abs
import kotlin.math.sqrt

/** Test-only synchronous CLI entry point. A UI application should call suspend APIs from its own scope. */
public fun runAcceptance(modelPath: String): String =
    runBlocking {
        withTimeout(30_000) {
            val apple = AppleProvider.onDevice()
            check(apple.descriptor.location == ExecutionLocation.ON_DEVICE)
            initializeConsumerRuntime(apple)
            try {
                // Availability probes do not generate, download, or route content to a cloud.
                check(apple.status().capabilities.contextWindowTokens > 0)
                val pcc = AppleProvider.privateCloudCompute()
                check(pcc.descriptor.location == ExecutionLocation.REMOTE)
                check(pcc.status().availability == ProviderAvailability.Unavailable(UnavailableReason.MISSING_ENTITLEMENT))
                verifyNotices()
                verifyAuthoredOnnxGraph(modelPath)
                "KMP_IOS_NATIVE_CONSUMER_PASS"
            } finally {
                shutdownConsumerRuntime()
            }
        }
    }

private fun verifyNotices() {
    check(OnnxIosRuntimeNotices.runtimeVersion == "1.24.3")
    check(OnnxIosRuntimeNotices.license.encodeUtf8().sha256().hex() ==
        "c250d6278f0b47a6439fb7592b08b58a55eb9f535aa49a1db63211c3f982b674")
    check(OnnxIosRuntimeNotices.thirdPartyNotices.encodeUtf8().sha256().hex() ==
        "fb0af774b4d7cffc5b9d046f2aaeade2f37df2f80abf8033c95dfffcc77a8866")
    check(OnnxIosRuntimeNotices.licenseSha256 == OnnxIosRuntimeNotices.license.encodeUtf8().sha256().hex())
    check(OnnxIosRuntimeNotices.thirdPartyNoticesSha256 == OnnxIosRuntimeNotices.thirdPartyNotices.encodeUtf8().sha256().hex())
    check(OnnxIosRuntimeNotices.nativeSourceInformationSha256 == "@@NATIVE_SOURCE_INFORMATION_SHA256@@")
    check(OnnxIosRuntimeNotices.nativeSourceInformation.encodeUtf8().sha256().hex() ==
        OnnxIosRuntimeNotices.nativeSourceInformationSha256)
    check(OnnxIosRuntimeNotices.nativeSourceInformation.contains("1d8b82b0740839c0de7f1242a3585e3390ff5f33"))
}

private suspend fun verifyAuthoredOnnxGraph(modelPath: String) {
    val tokenizer =
        BertWordPieceTokenizer(WordPieceVocabulary(listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "hello", "query")))
    val resources = LocalInferenceResources(1_024)
    val model =
        OnnxEmbeddingModel(
            path = modelPath,
            id = "independent-authored-fixture",
            revision = "authored-v1",
            dimensions = 2,
            vocabularySize = 6,
            estimatedResidentBytes = 1_024,
            maxSequenceTokens = 4,
        )
    val provider = createIosOnnxEmbeddingProvider(model, tokenizer, resources)
    check(provider.state.value == OnnxModelState.UNLOADED && resources.reservedBytes.value == 0L)
    try {
        check(provider.load() is InferenceResult.Success)
        check(resources.reservedBytes.value == 1_024L)
        val vector = provider.embed(EmbeddingRequest(EmbeddingPurpose.DOCUMENT, listOf("hello"))).single()
        check(vector.size == 2)
        check(abs(vector[0].toDouble() - 3 / sqrt(10.0)) < 1e-6)
        check(abs(vector[1].toDouble() - 1 / sqrt(10.0)) < 1e-6)
    } finally {
        check(provider.unload() is InferenceResult.Success)
    }
    check(provider.state.value == OnnxModelState.UNLOADED && resources.reservedBytes.value == 0L)
}
