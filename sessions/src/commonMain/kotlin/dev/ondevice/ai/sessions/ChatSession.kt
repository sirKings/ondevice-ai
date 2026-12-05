package dev.ondevice.ai.sessions

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.routing.RoutingPolicy
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.runtime.HybridAi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.random.Random

/**
 * A session handle bound to one stored generation until an explicit [create] or [resume].
 * Complete pairs commit atomically after normal inference; failed, partial, or cancelled work is not
 * appended before the store commit point. Concurrent handles/processes use version CAS, not hidden retries.
 * Use explicit turn IDs when retrying after uncertain completion. Providers and storage remain host-owned.
 */
public class ChatSession(
    public val id: SessionId,
    private val store: SessionStore,
    providers: List<InferenceProvider>,
    private val planner: ContextPlanner = RollingContextPlanner(),
    private val options: ChatOptions = ChatOptions(),
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val generationIdGenerator: () -> String = ::randomSessionIdentity,
) {
    private val registered = providers.toList()
    private val operations = Mutex()
    private val generation = MutableStateFlow<String?>(null)

    init {
        HybridAi(registered) // Validate registration without probing any provider.
        registered.forEach { requireIdentifier(it.descriptor.id.value, 256) }
    }

    /** The generator must return a fresh generation, including after deleting/recreating the same ID. */
    public suspend fun create(instructions: String = ""): SessionResult<SessionSnapshot> =
        withContext(processingDispatcher) {
            operations.withLock {
                requireSessionText(instructions, 32_768)
                val initial = SessionSnapshot(id, SessionVersion(generationIdGenerator(), 0), instructions)
                storage {
                    when (val result = store.create(initial)) {
                        is SessionWriteResult.Applied -> {
                            generation.value = initial.version.generation
                            SessionResult.Success(result.snapshot)
                        }
                        is SessionWriteResult.Conflict -> SessionResult.Failure(SessionFailure.AlreadyExists)
                    }
                }
            }
        }

    /** Explicitly attaches this handle to the current stored generation. */
    public suspend fun resume(): SessionResult<SessionSnapshot> =
        withContext(processingDispatcher) {
            operations.withLock {
                storage {
                    val snapshot = store.load(id) ?: return@storage SessionResult.Failure(SessionFailure.NotFound)
                    currentCoroutineContext().ensureActive()
                    generation.value = snapshot.version.generation
                    SessionResult.Success(snapshot)
                }
            }
        }

    public suspend fun snapshot(): SessionResult<SessionSnapshot> = withContext(processingDispatcher) { storage { loadBound() } }

    public suspend fun send(
        userText: String,
        turnId: ChatTurnId = ChatTurnId(randomSessionIdentity()),
        policy: RoutingPolicy = localOnly(),
    ): SessionResult<ChatResponse> {
        var result: SessionResult<ChatResponse>? = null
        stream(userText, turnId, policy).collect {
            when (it) {
                is ChatEvent.Completed -> result = SessionResult.Success(it.response)
                is ChatEvent.Failed -> result = SessionResult.Failure(it.error)
                else -> Unit
            }
        }
        return checkNotNull(result) { "Session execution ended without a terminal result" }
    }

    /**
     * Cold operation for one turn ID. Recollection replays a committed ID rather than generating twice.
     * Preview text is provisional. A slow consumer explicitly aborts generation without appending a turn.
     * Native ownership/commit work is independent of the collector returning from emit.
     */
    public fun stream(
        userText: String,
        turnId: ChatTurnId = ChatTurnId(randomSessionIdentity()),
        policy: RoutingPolicy = localOnly(),
    ): Flow<ChatEvent> =
        flow {
            require(userText.isNotBlank()) { "User text must not be blank" }
            requireSessionText(userText, 65_536)
            coroutineScope {
                val updates = Channel<ChatEvent>(options.eventBufferCapacity)
                val done = CompletableDeferred<SessionResult<ChatResponse>>()
                val producer =
                    launch(processingDispatcher) {
                        try {
                            val result =
                                operations.withLock {
                                    storage {
                                        execute(
                                            userText,
                                            turnId,
                                            policy,
                                        ) { updates.trySend(it).isSuccess }
                                    }
                                }
                            currentCoroutineContext().ensureActive()
                            done.complete(result)
                        } catch (failure: Throwable) {
                            done.completeExceptionally(failure)
                            throw failure
                        } finally {
                            updates.close()
                        }
                    }
                try {
                    for (event in updates) emit(event)
                    producer.join()
                    when (val result = done.await()) {
                        is SessionResult.Success -> emit(ChatEvent.Completed(result.value))
                        is SessionResult.Failure -> emit(ChatEvent.Failed(result.error))
                    }
                } finally {
                    updates.cancel()
                    producer.cancel()
                    withContext(NonCancellable) { producer.join() }
                }
            }
        }

    /** Runs one explicit local compression pass. Host-owned scheduling must respect backend eligibility. */
    public suspend fun compress(compressor: LocalSessionCompressor): SessionResult<SessionSnapshot> =
        withContext(processingDispatcher) {
            operations.withLock {
                storage {
                    val loaded = loadBound()
                    if (loaded is SessionResult.Failure) return@storage loaded
                    val snapshot = (loaded as SessionResult.Success).value
                    when (val result = compressor.summarize(snapshot)) {
                        is SessionResult.Failure -> result
                        is SessionResult.Success -> {
                            val summary = result.value ?: return@storage SessionResult.Success(snapshot)
                            currentCoroutineContext().ensureActive()
                            mutation(store.replaceSummary(id, snapshot.version, summary))
                        }
                    }
                }
            }
        }

    public suspend fun clearSummary(): SessionResult<SessionSnapshot> =
        withContext(processingDispatcher) {
            operations.withLock {
                storage {
                    when (val loaded = loadBound()) {
                        is SessionResult.Failure -> loaded
                        is SessionResult.Success -> mutation(store.replaceSummary(id, loaded.value.version, null))
                    }
                }
            }
        }

    public suspend fun delete(): SessionResult<Unit> =
        withContext(processingDispatcher) {
            operations.withLock {
                storage {
                    when (val loaded = loadBound()) {
                        is SessionResult.Failure -> loaded
                        is SessionResult.Success ->
                            when (val result = store.delete(id, loaded.value.version)) {
                                SessionDeleteResult.Deleted -> SessionResult.Success(Unit)
                                is SessionDeleteResult.Conflict -> SessionResult.Failure(SessionFailure.Conflict(result.currentVersion))
                            }
                    }
                }
            }
        }

    private suspend fun loadBound(): SessionResult<SessionSnapshot> {
        currentCoroutineContext().ensureActive()
        val snapshot = store.load(id) ?: return SessionResult.Failure(SessionFailure.NotFound)
        currentCoroutineContext().ensureActive()
        generation.compareAndSet(null, snapshot.version.generation)
        return if (generation.value == snapshot.version.generation) {
            SessionResult.Success(snapshot)
        } else {
            SessionResult.Failure(SessionFailure.Conflict(snapshot.version))
        }
    }

    private suspend fun execute(
        userText: String,
        turnId: ChatTurnId,
        policy: RoutingPolicy,
        publish: (ChatEvent) -> Boolean,
    ): SessionResult<ChatResponse> {
        val loaded = loadBound()
        if (loaded is SessionResult.Failure) return loaded
        val snapshot = (loaded as SessionResult.Success).value
        replay(snapshot, turnId, userText)?.let { return it }
        if (snapshot.turns.size == 10_000 || sourceCharacters(snapshot) + userText.length > 8_388_608) {
            return SessionResult.Failure(SessionFailure.HistoryLimit)
        }
        val wrappers = registered.map { SessionProvider(it, snapshot, userText, planner, policy.safetyMarginTokens) }
        var response: TextResponse? = null
        var failure: SessionFailure? = null
        HybridAi(wrappers)
            .stream(GenerationRequest(userText, options.maxOutputTokens), policy)
            .takeWhile { event ->
                val update =
                    when (event) {
                        is InferenceEvent.AttemptStarted -> ChatEvent.AttemptStarted(event.attempt)
                        is InferenceEvent.AttemptFailed -> ChatEvent.AttemptFailed(event.attempt, event.failure, event.willFallback)
                        is InferenceEvent.TextUpdated -> {
                            if (event.text.length > options.maxResponseCharacters) {
                                failure = SessionFailure.OutputLimit
                                return@takeWhile false
                            }
                            ChatEvent.TextUpdated(event.attempt, event.text)
                        }
                        else -> null
                    }
                if (update != null && !publish(update)) {
                    failure = SessionFailure.SlowConsumer
                    false
                } else {
                    yield()
                    true
                }
            }.collect {
                when (it) {
                    is InferenceEvent.Completed -> response = it.response
                    is InferenceEvent.Failed -> failure = SessionFailure.Inference(it.error)
                    else -> Unit
                }
            }
        currentCoroutineContext().ensureActive()
        failure?.let { return SessionResult.Failure(it) }
        val completed = checkNotNull(response) { "Session inference ended without a terminal result" }
        try {
            requireSessionText(completed.text, options.maxResponseCharacters)
        } catch (
            _: IllegalArgumentException,
        ) {
            return SessionResult.Failure(SessionFailure.InvalidOutput)
        }
        if (sourceCharacters(snapshot) + userText.length + completed.text.length >
            8_388_608
        ) {
            return SessionResult.Failure(SessionFailure.HistoryLimit)
        }
        val turn =
            ChatTurn(
                turnId,
                snapshot.turns.size.toLong() + 1,
                userText,
                completed.text,
                completed.attempt,
                completed.usage.inputTokens,
                completed.usage.outputTokens,
            )
        val selection = wrappers.single { it.descriptor.id == completed.attempt.provider.id }.prepared?.selection
        currentCoroutineContext().ensureActive()
        return when (val saved = store.append(id, snapshot.version, turn)) {
            is SessionWriteResult.Applied -> SessionResult.Success(ChatResponse(turn, saved.snapshot.version, selection, false))
            is SessionWriteResult.Conflict -> {
                val current = store.load(id)
                if (current != null && current.version.generation == snapshot.version.generation) {
                    replay(current, turnId, userText) ?: SessionResult.Failure(SessionFailure.Conflict(saved.currentVersion))
                } else {
                    SessionResult.Failure(SessionFailure.Conflict(saved.currentVersion))
                }
            }
        }
    }
}

private fun replay(
    snapshot: SessionSnapshot,
    id: ChatTurnId,
    user: String,
): SessionResult<ChatResponse>? {
    val existing = snapshot.turns.firstOrNull { it.id == id } ?: return null
    return if (existing.userText == user) {
        SessionResult.Success(ChatResponse(existing, snapshot.version, null, true))
    } else {
        SessionResult.Failure(SessionFailure.IdempotencyConflict)
    }
}

private class SessionProvider(
    private val delegate: InferenceProvider,
    private val snapshot: SessionSnapshot,
    private val user: String,
    private val planner: ContextPlanner,
    private val margin: Int,
) : InferenceProvider {
    override val descriptor: ProviderDescriptor = delegate.descriptor
    private var capabilities: ProviderCapabilities? = null
    var prepared: ContextPlan? = null
        private set

    override suspend fun status(): ProviderStatus {
        checkDescriptor()
        val status = delegate.status()
        currentCoroutineContext().ensureActive()
        checkDescriptor()
        capabilities = status.capabilities
        return status
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        checkDescriptor()
        return when (
            val result =
                planner.plan(snapshot, user, request.maxOutputTokens, checkNotNull(capabilities), margin) { candidate ->
                    try {
                        checkDescriptor()
                        val count = delegate.countTokens(candidate)
                        currentCoroutineContext().ensureActive()
                        checkDescriptor()
                        count
                    } catch (failure: ProviderException) {
                        if (failure.failure.providerId !=
                            descriptor.id
                        ) {
                            throw ProviderException(ProviderFailure(descriptor.id, FailureReason.PROTOCOL_VIOLATION))
                        }
                        throw failure
                    }
                }
        ) {
            is ContextPlanResult.Fitted -> {
                check(
                    result.plan.request.maxOutputTokens == request.maxOutputTokens &&
                        result.plan.request.requiredCapabilities == request.requiredCapabilities &&
                        result.plan.request.outputConstraint == null,
                ) {
                    "Context planner changed request execution metadata"
                }
                prepared = result.plan
                result.plan.selection.inputTokens
            }
            ContextPlanResult.TooLarge -> throw ProviderException(ProviderFailure(descriptor.id, FailureReason.CONTEXT_EXCEEDED))
        }
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            checkDescriptor()
            emitAll(delegate.stream(checkNotNull(prepared).request))
            currentCoroutineContext().ensureActive()
            checkDescriptor()
        }

    private fun checkDescriptor() {
        if (delegate.descriptor != descriptor) throw ProviderException(ProviderFailure(descriptor.id, FailureReason.PROTOCOL_VIOLATION))
    }
}

private fun sourceCharacters(snapshot: SessionSnapshot): Long =
    snapshot.instructions.length.toLong() +
        snapshot.turns.sumOf { it.userText.length.toLong() + it.assistantText.length }

private fun mutation(result: SessionWriteResult): SessionResult<SessionSnapshot> =
    when (result) {
        is SessionWriteResult.Applied -> SessionResult.Success(result.snapshot)
        is SessionWriteResult.Conflict -> SessionResult.Failure(SessionFailure.Conflict(result.currentVersion))
    }

private suspend fun <T> storage(block: suspend () -> SessionResult<T>): SessionResult<T> =
    try {
        val result = block()
        currentCoroutineContext().ensureActive()
        result
    } catch (failure: SessionStorageException) {
        currentCoroutineContext().ensureActive()
        SessionResult.Failure(SessionFailure.Storage(failure.reason))
    }

private fun randomSessionIdentity(): String = Random.nextBytes(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
