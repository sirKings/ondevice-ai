import Foundation

package enum AppleModelCapacityResult<State: Equatable>: Equatable {
    case ready(Int32)
    case unavailable(State)
    case notReady
}

package enum AppleModelCapacityError: Error {
    case invalidCapacity
}

/// Resolves actual context metadata without generating text or inventing an available budget.
/// Unavailable models are never prepared or queried for capacity. An available model with
/// uninitialized metadata may load local resources through one retained preparation session.
/// The deadline and cancellation are cooperative: synchronous native getters/prewarm cannot
/// be interrupted, and this function does not acknowledge completion of OS-internal work.
package func prepareAppleModelCapacity<State: Equatable>(
    available: State,
    availability: () -> State,
    contextSize: () -> Int,
    prepare: () async throws -> AnyObject,
    now: () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
    sleep: (TimeInterval) async throws -> Void = { seconds in
        try await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
    }
) async throws -> AppleModelCapacityResult<State> {
    let deadline = now() + 30
    var preparation: AnyObject?
    defer { withExtendedLifetime(preparation) {} }

    while true {
        try Task.checkCancellation()
        guard now() < deadline else { return .notReady }
        let state = availability()
        try Task.checkCancellation()
        guard state == available else { return .unavailable(state) }
        guard now() < deadline else { return .notReady }
        let capacity = contextSize()
        try Task.checkCancellation()
        if capacity > Int(Int32.max) { throw AppleModelCapacityError.invalidCapacity }
        guard now() < deadline else { return .notReady }
        if capacity > 0 { return .ready(Int32(capacity)) }

        if preparation == nil {
            // A synchronous metadata read may have taken time; do not prepare
            // if the OS has since changed to a genuinely unavailable state.
            let state = availability()
            try Task.checkCancellation()
            guard state == available else { return .unavailable(state) }
            guard now() < deadline else { return .notReady }
            preparation = try await prepare()
            try Task.checkCancellation()
        } else {
            let remaining = deadline - now()
            guard remaining > 0 else { return .notReady }
            try await sleep(min(0.5, remaining))
            try Task.checkCancellation()
        }
    }
}
