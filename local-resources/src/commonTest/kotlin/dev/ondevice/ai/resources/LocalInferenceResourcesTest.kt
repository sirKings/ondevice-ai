package dev.ondevice.ai.resources

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LocalInferenceResourcesTest {
    @Test
    fun rejectsInvalidConfigurationAndReservationSizes() {
        for (budget in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertFailsWith<IllegalArgumentException> { LocalInferenceResources(budget) }
        }
        for (permits in listOf(0, -1, Int.MIN_VALUE)) {
            assertFailsWith<IllegalArgumentException> { LocalInferenceResources(1, permits) }
        }
        val resources = LocalInferenceResources(10)
        for (bytes in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertFailsWith<IllegalArgumentException> { resources.tryReserve(bytes) }
        }
        assertEquals(0L, resources.reservedBytes.value)
    }

    @Test
    fun reservesUpToExactCapacityAndReusesReleasedBudget() {
        val resources = LocalInferenceResources(100)
        assertEquals(100L, resources.maxResidentBytes)
        val first = assertNotNull(resources.tryReserve(40))
        assertEquals(40L, first.bytes)
        assertEquals(40L, resources.reservedBytes.value)
        val second = assertNotNull(resources.tryReserve(60))
        assertEquals(100L, resources.reservedBytes.value)
        assertNull(resources.tryReserve(1))
        assertEquals(100L, resources.reservedBytes.value)
        first.close()
        assertEquals(60L, resources.reservedBytes.value)
        val replacement = assertNotNull(resources.tryReserve(40))
        assertEquals(100L, resources.reservedBytes.value)
        second.close()
        replacement.close()
        assertEquals(0L, resources.reservedBytes.value)
    }

    @Test
    fun oversizedSingleReservationDoesNotChangeAccounting() {
        val resources = LocalInferenceResources(10)
        assertNull(resources.tryReserve(11))
        assertNull(resources.tryReserve(Long.MAX_VALUE))
        assertEquals(0L, resources.reservedBytes.value)
        assertNotNull(resources.tryReserve(10)).close()
    }

    @Test
    fun avoidsOverflowAtLongMaximumBudget() {
        val resources = LocalInferenceResources(Long.MAX_VALUE)
        val first = assertNotNull(resources.tryReserve(Long.MAX_VALUE - 1))
        assertNull(resources.tryReserve(2))
        val lastByte = assertNotNull(resources.tryReserve(1))
        assertEquals(Long.MAX_VALUE, resources.reservedBytes.value)
        assertNull(resources.tryReserve(Long.MAX_VALUE))
        lastByte.close()
        first.close()
        assertEquals(0L, resources.reservedBytes.value)
        val whole = assertNotNull(resources.tryReserve(Long.MAX_VALUE))
        assertNull(resources.tryReserve(1))
        whole.close()
        assertEquals(0L, resources.reservedBytes.value)
    }

    @Test
    fun duplicateCloseNeverReleasesAnotherModelsReservation() {
        val resources = LocalInferenceResources(10)
        val first = assertNotNull(resources.tryReserve(4))
        val second = assertNotNull(resources.tryReserve(6))
        first.close()
        first.close()
        assertEquals(6L, resources.reservedBytes.value)
        assertNull(resources.tryReserve(5))
        second.close()
        first.close()
        second.close()
        assertEquals(0L, resources.reservedBytes.value)
    }

    @Test
    fun concurrentAdmissionNeverOversubscribesBudget() =
        runTest {
            val resources = LocalInferenceResources(7)
            val start = CompletableDeferred<Unit>()
            val leases =
                (0 until 128).map {
                    async(Dispatchers.Default) {
                        start.await()
                        resources.tryReserve(1)
                    }
                }
            start.complete(Unit)
            val admitted = leases.awaitAll().filterNotNull()
            assertEquals(7, admitted.size)
            assertEquals(7L, resources.reservedBytes.value)
            admitted.map { lease -> async(Dispatchers.Default) { lease.close() } }.awaitAll()
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun concurrentDuplicateCloseReleasesExactlyOnce() =
        runTest {
            val resources = LocalInferenceResources(10)
            val first = assertNotNull(resources.tryReserve(4))
            val second = assertNotNull(resources.tryReserve(6))
            val start = CompletableDeferred<Unit>()
            val closers =
                (0 until 128).map {
                    async(Dispatchers.Default) {
                        start.await()
                        first.close()
                    }
                }
            start.complete(Unit)
            closers.awaitAll()
            assertEquals(6L, resources.reservedBytes.value)
            second.close()
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun returnsBlockValueAndReleasesPermit() =
        runTest {
            val resources = LocalInferenceResources(1)
            val value = Any()
            assertSame(value, resources.withExecution { value })
            assertEquals(42, resources.withExecution { 42 })
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun failureReleasesPermitAndPreservesApplicationException() =
        runTest {
            val resources = LocalInferenceResources(1)
            val failure = ApplicationFailure(Any())
            assertSame(failure, assertFailsWith<ApplicationFailure> { resources.withExecution { throw failure } })
            assertEquals("next", resources.withExecution { "next" })
        }

    @Test
    fun cancellationWhileQueuedDoesNotRunBlockOrLeakPermit() =
        runTest {
            val resources = LocalInferenceResources(1)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder =
                launch {
                    resources.withExecution {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            entered.await()
            var queuedRan = false
            val queued = launch { resources.withExecution { queuedRan = true } }
            runCurrent()
            assertFalse(queuedRan)
            queued.cancelAndJoin()
            release.complete(Unit)
            holder.join()
            assertFalse(queuedRan)
            assertEquals("available", resources.withExecution { "available" })
        }

    @Test
    fun cancellationOfActiveOperationRunsCleanupAndReleasesPermit() =
        runTest {
            val resources = LocalInferenceResources(1)
            val entered = CompletableDeferred<Unit>()
            val cleaned = CompletableDeferred<Unit>()
            val operation =
                launch {
                    resources.withExecution {
                        entered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cleaned.complete(Unit)
                        }
                    }
                }
            entered.await()
            operation.cancelAndJoin()
            assertTrue(cleaned.isCompleted)
            assertTrue(operation.isCancelled)
            assertEquals("available", resources.withExecution { "available" })
        }

    @Test
    fun alreadyCancelledCallerCannotEnterEvenWithFreePermit() =
        runTest {
            val resources = LocalInferenceResources(1)
            var ran = false
            val operation =
                launch {
                    currentCoroutineContext().cancel()
                    resources.withExecution { ran = true }
                }
            operation.join()
            assertTrue(operation.isCancelled)
            assertFalse(ran)
            assertEquals("available", resources.withExecution { "available" })
        }

    @Test
    fun nonSuspendingBlockCannotReturnSuccessAfterSelfCancellation() =
        runTest {
            val resources = LocalInferenceResources(1)
            var returned = false
            val operation =
                launch {
                    resources.withExecution {
                        currentCoroutineContext().cancel()
                        "cancelled result"
                    }
                    returned = true
                }
            operation.join()
            assertTrue(operation.isCancelled)
            assertFalse(returned)
            assertEquals("available", resources.withExecution { "available" })
        }

    @Test
    fun honorsConfiguredParallelExecutionLimit() =
        runTest {
            val resources = LocalInferenceResources(1, maxConcurrentOperations = 2)
            val active = MutableStateFlow(0)
            val peak = MutableStateFlow(0)
            val bothEntered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holders =
                (0 until 2).map {
                    launch {
                        resources.withExecution {
                            active.update { it + 1 }
                            peak.update { maxOf(it, active.value) }
                            if (active.value == 2) bothEntered.complete(Unit)
                            try {
                                release.await()
                            } finally {
                                active.update { it - 1 }
                            }
                        }
                    }
                }
            bothEntered.await()
            var thirdRan = false
            val queued = launch { resources.withExecution { thirdRan = true } }
            runCurrent()
            assertFalse(thirdRan)
            assertEquals(2, peak.value)
            release.complete(Unit)
            holders.forEach { it.join() }
            queued.join()
            assertTrue(thirdRan)
            assertEquals(0, active.value)
        }

    @Test
    fun operationPermitsDoNotReleaseResidentMemoryLeases() =
        runTest {
            val resources = LocalInferenceResources(100)
            val lease = assertNotNull(resources.tryReserve(80))
            resources.withExecution { Unit }
            assertEquals(80L, resources.reservedBytes.value)
            val failure =
                assertFailsWith<IllegalStateException> {
                    resources.withExecution { throw IllegalStateException("operation failed") }
                }
            assertIs<IllegalStateException>(failure)
            assertEquals(80L, resources.reservedBytes.value)
            lease.close()
            assertEquals(0L, resources.reservedBytes.value)
        }
}

private class ApplicationFailure(
    val payload: Any,
) : IllegalStateException("application operation failed")
