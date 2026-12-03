# Shared local inference resources

`LocalInferenceResources` coordinates estimated model residency and concurrent
local operations across Android, iOS, and JVM. An application should create one
shared instance and inject it into its generation, embedding, and compression
adapters. Separate instances enforce separate budgets and do not coordinate with
each other or with operating-system AI services.

```kotlin
val resources = LocalInferenceResources(
    maxResidentBytes = 512L * 1024 * 1024,
    maxConcurrentOperations = 1,
)

val lease = resources.tryReserve(estimatedModelAndContextBytes)
    ?: return reportInsufficientLocalBudget()

// Keep the lease for the loaded model's complete resident lifetime.
val response = resources.withExecution {
    localEngine.generate(request)
}

// At the model's lifecycle boundary, after all native work has stopped:
closeAndAwaitNativeTeardown()
lease.close()
```

The engine methods and error handler in the example belong to the host adapter.
The estimate should cover model weights, context/KV buffers, and native/runtime
overhead. The numbers are **admission estimates**, not measured process memory,
available physical RAM, a safe default for every device, or a hard operating-system
memory guarantee. Device memory and thermal checks remain adapter responsibilities.

`tryReserve` never waits, downloads, loads, or evicts a model. It atomically admits
a positive byte estimate when the remaining budget permits it. Oversized requests
return null without changing accounting. Arithmetic remains safe for budgets up to
`Long.MAX_VALUE`. The `reservedBytes` state is observable and conflated; observers
can miss intermediate values, while atomic admission always enforces the budget.

`ModelMemoryLease.close()` is thread-safe and idempotent. It only releases the
reservation; it does not cancel native work or free a native model. Hold the lease
through cancellation and teardown. Release it only when the owning adapter has
confirmed native cleanup. A failed or unresolved teardown must not free admission
capacity for another model while the original allocation might remain resident.

`withExecution` acquires a coroutine semaphore permit independently of memory
reservations. Queued work is cancellable, and permits are released on normal return,
failure, and cancellation. Already-cancelled work cannot enter the block, and a
block that cancels its own coroutine cannot return a successful result. The helper
does not dispatch blocking work; adapters must choose an appropriate dispatcher,
cooperate with cancellation, and wait for their native work to finish before the
execution block exits. It does not provide OS background scheduling or priority
preemption. Permits are not reentrant: an operation must not acquire another permit
from the same instance while already holding one. Prepare dependent stages before
acquiring the operation permit.

Common tests exercise exact-capacity admission, overflow, duplicate close, real
parallel reservation contention, permit limits, application errors, queued/active
cancellation, and the independence of operation permits from model residency.
No model weights or hardware benchmarks are involved in these tests.
