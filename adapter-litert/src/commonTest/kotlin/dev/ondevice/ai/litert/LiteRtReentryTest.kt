package dev.ondevice.ai.litert

import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.TokenUsage
import dev.ondevice.ai.resources.LocalInferenceResources
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LiteRtReentryTest {
    @Test
    fun completedNativeStreamDoesNotHoldExecutionPermitDuringCollectorWork() =
        runTest {
            val resources = LocalInferenceResources(200, maxConcurrentOperations = 1)
            val nativeA = ImmediateBackend()
            val nativeB = ImmediateBackend()
            val a = provider(nativeA, resources)
            val b = provider(nativeB, resources)
            assertIs<InferenceResult.Success<Unit>>(a.load())
            assertIs<InferenceResult.Success<Unit>>(b.load())
            val events = mutableListOf<ProviderEvent>()

            try {
                withTimeout(1_000) {
                    a.stream(request()).collect { event ->
                        events += event
                        if (event is ProviderEvent.TextDelta) {
                            assertTrue(nativeA.terminalDelivered)
                            assertEquals(3, b.countTokens(request()).tokens)
                        }
                    }
                }
                assertEquals(
                    listOf<ProviderEvent>(ProviderEvent.TextDelta("answer"), ProviderEvent.Completed(TokenUsage(3, 1))),
                    events,
                )
                assertEquals(1, nativeB.countCalls)
                assertEquals(200L, resources.reservedBytes.value)
            } finally {
                a.unload()
                b.unload()
            }
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun collectorCanUnloadSameProviderAfterNativeTerminalCallback() =
        runTest {
            val resources = LocalInferenceResources(100)
            val backend = ImmediateBackend()
            val provider = provider(backend, resources)
            assertIs<InferenceResult.Success<Unit>>(provider.load())
            val events = mutableListOf<ProviderEvent>()

            try {
                withTimeout(1_000) {
                    provider.stream(request()).collect { event ->
                        events += event
                        if (event is ProviderEvent.TextDelta) {
                            assertTrue(backend.terminalDelivered)
                            assertIs<InferenceResult.Success<Unit>>(provider.unload())
                            assertEquals(LiteRtModelState.UNLOADED, provider.state.value)
                            assertEquals(0L, resources.reservedBytes.value)
                        }
                    }
                }
                assertEquals(
                    listOf<ProviderEvent>(ProviderEvent.TextDelta("answer"), ProviderEvent.Completed(TokenUsage(3, 1))),
                    events,
                )
                assertEquals(1, backend.unloadCalls)
            } finally {
                provider.unload()
            }
            assertEquals(0L, resources.reservedBytes.value)
        }

    private fun provider(
        backend: LiteRtBackend,
        resources: LocalInferenceResources,
    ): LiteRtProvider =
        LiteRtProvider(
            backend,
            LiteRtModel("/trusted/model.litertlm", contextWindowTokens = 512, maxOutputTokens = 64, estimatedResidentBytes = 100),
            resources,
        )

    private fun request(): GenerationRequest = GenerationRequest("synthetic prompt", maxOutputTokens = 32)

    private class ImmediateBackend : LiteRtBackend {
        var terminalDelivered = false
        var countCalls = 0
        var unloadCalls = 0
        private var loaded = false

        override fun load(
            model: LiteRtModel,
            callback: LiteRtCompletionCallback,
        ): LiteRtOperation {
            loaded = true
            callback.onSuccess()
            return FinishedOperation
        }

        override fun unload(callback: LiteRtCompletionCallback): LiteRtOperation {
            loaded = false
            unloadCalls++
            callback.onSuccess()
            return FinishedOperation
        }

        override fun countTokens(
            prompt: String,
            callback: LiteRtTokenCountCallback,
        ): LiteRtOperation {
            check(loaded)
            countCalls++
            callback.onCount(3, exact = true)
            return FinishedOperation
        }

        override fun stream(
            prompt: String,
            maxOutputTokens: Int,
            callback: LiteRtStreamCallback,
        ): LiteRtOperation {
            check(loaded)
            terminalDelivered = false
            callback.onDelta("answer")
            terminalDelivered = true
            callback.onCompleted(3, 1)
            return FinishedOperation
        }
    }

    private object FinishedOperation : LiteRtOperation {
        override fun cancel() = Unit
    }
}
