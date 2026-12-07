package consumer.android

import android.app.Application
import dev.ondevice.ai.litert.AndroidLiteRtBackend
import dev.ondevice.ai.litert.LiteRtModel
import dev.ondevice.ai.litert.LiteRtProvider
import dev.ondevice.ai.onnx.AndroidOnnxEmbeddingBackend
import dev.ondevice.ai.onnx.OnnxEmbeddingModel
import dev.ondevice.ai.onnx.OnnxEmbeddingProvider
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.runtime.OnDeviceAi
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.WordPieceVocabulary
import java.io.File

/** Compile/package smoke only. These paths/vocabulary are fixtures, not installed model assets. */
class ConsumerApplication : Application() {
    private lateinit var embeddings: OnnxEmbeddingProvider

    override fun onCreate() {
        super.onCreate()
        val resources = LocalInferenceResources(768L * 1024 * 1024)
        val text =
            LiteRtProvider(
                AndroidLiteRtBackend(),
                LiteRtModel(File(filesDir, "not-installed.litertlm").path, 2048, 64, 512L * 1024 * 1024),
                resources,
            )
        val vocabulary = WordPieceVocabulary(listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]"))
        embeddings =
            OnnxEmbeddingProvider(
                AndroidOnnxEmbeddingBackend(),
                OnnxEmbeddingModel(
                    File(filesDir, "not-installed.onnx").path,
                    "compile-fixture", "0".repeat(64), 384, vocabulary.tokenCount,
                    256L * 1024 * 1024,
                ),
                BertWordPieceTokenizer(vocabulary),
                resources,
            )
        // Register the real, unloaded adapter. Never call load, generation or embeddings here.
        OnDeviceAi.initialize(text, maxOutputTokens = 64, policy = localOnly(maxAttempts = 1))
    }
}
