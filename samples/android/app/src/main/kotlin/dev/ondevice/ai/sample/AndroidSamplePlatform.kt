package dev.ondevice.ai.sample

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.UnavailableReason
import dev.ondevice.ai.litert.AndroidLiteRtBackend
import dev.ondevice.ai.litert.LiteRtModel
import dev.ondevice.ai.litert.LiteRtModelState
import dev.ondevice.ai.litert.LiteRtProvider
import dev.ondevice.ai.mlkit.MlKitDownloadEvent
import dev.ondevice.ai.mlkit.MlKitProvider
import dev.ondevice.ai.onnx.AndroidOnnxEmbeddingBackend
import dev.ondevice.ai.onnx.OnnxEmbeddingModel
import dev.ondevice.ai.onnx.OnnxEmbeddingProvider
import dev.ondevice.ai.onnx.OnnxModelState
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.EmbeddingProvider
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.WordPieceVocabulary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.InputStream

/** Android SDK ownership. DefaultSampleRuntime serializes calls and drains work before release. */
class AndroidSamplePlatform(
    private val foreground: ForegroundTracker,
    private val catalog: DemoModelCatalog,
    private val installer: ModelPackInstaller,
    private val resources: LocalInferenceResources,
) : SamplePlatform {
    private val demo = DemoInferenceProvider(if (BuildConfig.TEST_HOST) 150 else 70)
    private var system: MlKitProvider? = null
    private var text: LiteRtProvider? = null
    private var search: OnnxEmbeddingProvider? = null
    private var systemStatus = "Check availability while this app is in the foreground."
    private val unloadedText = UnloadedTextProvider()
    private val systemProxy =
        object : InferenceProvider {
            override val descriptor = ProviderDescriptor(ProviderId("sample-system"), ExecutionLocation.ON_DEVICE)

            override suspend fun status(): ProviderStatus =
                if (foreground.isActive) {
                    systemProvider().status()
                } else {
                    ProviderStatus(ProviderAvailability.Unavailable(UnavailableReason.BACKGROUND_RESTRICTED), ProviderCapabilities(1))
                }

            override suspend fun countTokens(request: GenerationRequest) = systemProvider().countTokens(request)

            override fun stream(request: GenerationRequest): Flow<ProviderEvent> = flow { emitAll(systemProvider().stream(request)) }
        }

    override fun provider(backend: TextBackend): InferenceProvider =
        when (backend) {
            TextBackend.DEMO -> demo
            TextBackend.SYSTEM -> systemProxy
            TextBackend.DOWNLOADED -> text ?: unloadedText
        }

    override fun embeddings(): EmbeddingProvider =
        search?.takeIf { it.state.value == OnnxModelState.READY }
            ?: throw SampleFailure("Import the demo pack and load the search model first.")

    override suspend fun modelSummary(): ModelSummary =
        withContext(Dispatchers.IO) {
            ModelSummary(
                textImported = installer.isInstalled(catalog.text.asset),
                searchImported = installer.isInstalled(catalog.search.graph) && installer.isInstalled(catalog.search.vocabulary),
                textLoaded = text?.state?.value == LiteRtModelState.READY,
                searchLoaded = search?.state?.value == OnnxModelState.READY,
                inboxAvailable = installer.inboxFile.isFile,
                reservedBytes = resources.reservedBytes.value,
                systemStatus = systemStatus,
            )
        }

    override suspend fun checkSystem(): String {
        try {
            systemStatus =
                when (val availability = systemProxy.status().availability) {
                    ProviderAvailability.Available -> "System model ready for local generation."
                    is ProviderAvailability.Unavailable ->
                        when (availability.reason) {
                            UnavailableReason.BACKGROUND_RESTRICTED -> "Bring this app to the foreground before checking."
                            UnavailableReason.MODEL_NOT_READY -> "System model is not ready. A download may be available."
                            UnavailableReason.UNSUPPORTED_DEVICE -> "This device does not support the system-model API."
                            UnavailableReason.QUOTA_EXHAUSTED -> "System-model quota is currently exhausted."
                            UnavailableReason.RESOURCE_LIMITED -> "The system model is busy or resource limited."
                            else -> "System model is unavailable on this device right now."
                        }
                }
            return systemStatus
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ProviderException) {
            systemStatus = "The system model could not report availability."
            throw SampleFailure(systemStatus)
        }
    }

    override suspend fun downloadSystem(onProgress: (String) -> Unit) {
        systemProvider().download().collect { event ->
            when (event) {
                is MlKitDownloadEvent.Started -> onProgress("System model download requested")
                is MlKitDownloadEvent.Progress -> onProgress("System model: ${event.bytesDownloaded / 1_048_576} MiB received")
                MlKitDownloadEvent.Completed -> onProgress("System model download completed")
                is MlKitDownloadEvent.Failed -> throw SampleFailure("The system model could not be downloaded: ${event.failure.reason}.")
            }
        }
        checkSystem()
    }

    override suspend fun importModels(open: () -> InputStream) {
        releaseModels()
        installer.importPack(open)
    }

    override suspend fun importInboxModels() {
        releaseModels()
        installer.importInbox()
    }

    override suspend fun loadTextModel() {
        if (text?.state?.value == LiteRtModelState.READY) return
        val file = installer.verifyInstalled(catalog.text.asset)
        val provider =
            text ?: LiteRtProvider(
                AndroidLiteRtBackend(),
                LiteRtModel(file.path, catalog.text.contextTokens, catalog.text.maxOutputTokens, catalog.text.residentBytes),
                resources,
                providerId = ProviderId("sample-litert"),
                maximumResponseCharacters = 16_384,
            ).also { text = it }
        provider.load().requireSuccess("The local text model could not be loaded")
    }

    override suspend fun loadSearchModel() {
        if (search?.state?.value == OnnxModelState.READY) return
        val graph = installer.verifyInstalled(catalog.search.graph)
        val vocabulary = installer.verifyInstalled(catalog.search.vocabulary)
        val tokenizer = withContext(Dispatchers.IO) { BertWordPieceTokenizer(WordPieceVocabulary(vocabulary.readLines())) }
        val provider =
            search ?: OnnxEmbeddingProvider(
                AndroidOnnxEmbeddingBackend(),
                OnnxEmbeddingModel(
                    graph.path,
                    "all-MiniLM-L6-v2",
                    catalog.assets.single { it.entry == catalog.search.graph }.sha256,
                    catalog.search.dimensions,
                    catalog.search.vocabularySize,
                    catalog.search.residentBytes,
                    maxSequenceTokens = catalog.search.maxTokens,
                ),
                tokenizer,
                resources,
                providerId = ProviderId("sample-search"),
            ).also { search = it }
        provider.load().requireSuccess("The local search model could not be loaded")
    }

    override suspend fun releaseModels() {
        var problem: Exception? = null
        try {
            text?.unload()?.requireSuccess("The text model still needs cleanup; retry Unload models")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            problem = failure
        }
        try {
            search?.unload()?.requireSuccess("The search model still needs cleanup; retry Unload models")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            problem = problem ?: failure
        }
        try {
            system?.close()
            system = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            problem = problem ?: failure
        }
        problem?.let { throw it }
    }

    private fun systemProvider(): MlKitProvider {
        if (!foreground.isActive) throw SampleFailure("Bring this app to the foreground first.")
        return system ?: MlKitProvider
            .create(
                executionAllowed = { foreground.isActive },
                id = ProviderId("sample-system"),
            ).also { system = it }
    }
}

private fun InferenceResult<Unit>.requireSuccess(message: String) {
    if (this is InferenceResult.Failure) {
        val code = (error as? InferenceFailure.Provider)?.failure?.reason?.name ?: "UNAVAILABLE"
        throw SampleFailure("$message ($code).")
    }
}

private class UnloadedTextProvider : InferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId("sample-litert"), dev.ondevice.ai.core.ExecutionLocation.ON_DEVICE)

    override suspend fun status() =
        ProviderStatus(ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY), ProviderCapabilities(1024, 128))

    override suspend fun countTokens(request: GenerationRequest): TokenCount = throw notReady()

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> = throw notReady()

    private fun notReady() = ProviderException(ProviderFailure(descriptor.id, FailureReason.UNAVAILABLE))
}
