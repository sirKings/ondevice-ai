import Foundation
import FoundationModels
import OnDeviceAI
import OnDeviceAIApple
import XCTest

/// Positive real-model acceptance. Select only on a host that reports the model ready.
/// Unavailable hardware/assets fail explicitly; these cases never substitute fixtures or skip.
final class FoundationModelsDeviceAcceptanceTests: XCTestCase {
    func testRealModelAvailabilityAndContextCapacity() async throws {
        try await acceptanceCase("IOS-FM-01") {
            let (_, status) = try await self.readyFoundationBackend()
            return ["modelReady": true, "contextCapacity": Int(status.capacity)]
        }
    }

    func testRealTokenCounting() async throws {
        try await acceptanceCase("IOS-FM-02") {
            let (backend, status) = try await self.readyFoundationBackend()
            let done = self.expectation(description: "real native token count")
            let probe = TokenProbe(done)
            let operation = backend.countTokens(prompt: acceptancePrompt, callback: probe)
            await self.fulfillment(of: [done], timeout: 30)
            let observed = probe.state.read()
            guard observed.received else { operation.cancel(); throw AcceptanceIssue.callbackTimeout }
            try requireAcceptance(observed.failure == nil, .tokenCountingFailure)
            try requireAcceptance(observed.tokens > 0 && observed.tokens < status.capacity, .invalidTokenCount)
            if #available(iOS 26.4, *) { try requireAcceptance(observed.exact, .invalidTokenCount) }
            return ["inputTokenCount": Int(observed.tokens), "nativeCountExact": observed.exact]
        }
    }

    func testRealStreamingCompletesWithinDeclaredOutputReserve() async throws {
        try await acceptanceCase("IOS-FM-03") {
            let (backend, _) = try await self.readyFoundationBackend()
            let observed = try await self.foundationStream(backend, prompt: acceptancePrompt)
            try validateCompletedStream(observed)
            return ["completed": true, "visibleUpdates": observed.updates,
                    "outputCharacters": observed.text.utf16.count,
                    "nativeUsageKnown": observed.outputTokens >= 0,
                    "outputTokenCount": Int(observed.outputTokens)]
        }
    }

    func testRealNativeGuidedObjectIsCompleteAndStrictlyValidated() async throws {
        try await acceptanceCase("IOS-FM-04") {
            let (backend, _) = try await self.readyFoundationBackend()
            let done = self.expectation(description: "native schema compatibility")
            let schema = SchemaProbe(done)
            let operation = backend.checkSchema(schemaJson: acceptanceSchema, callback: schema)
            await self.fulfillment(of: [done], timeout: 20)
            let checked = schema.state.read()
            guard checked.received else { operation.cancel(); throw AcceptanceIssue.callbackTimeout }
            try requireAcceptance(checked.supported, .schemaUnsupported)
            let observed = try await self.foundationStream(backend, prompt: acceptanceStructuredPrompt, structured: true)
            try validateCompletedStream(observed)
            try validateBooleanObject(observed.text)
            return ["nativeSchemaSupported": true, "completeObjectValidated": true,
                    "outputCharacters": observed.text.utf16.count]
        }
    }

    func testActiveCancellationStopsCallbacksAndNextRealRequestCompletes() async throws {
        try await acceptanceCase("IOS-FM-05") {
            let (backend, _) = try await self.readyFoundationBackend()
            let visible = self.expectation(description: "real visible snapshot before cancellation")
            let terminal = XCTestExpectation(description: "cancelled native operation has no terminal callback")
            terminal.isInverted = true
            let slot = CancellationSlot()
            defer { slot.cancel(); slot.clear() }
            let probe = StreamProbe(terminal: terminal, firstVisible: { slot.cancel(); visible.fulfill() })
            let operation = backend.stream(
                prompt: "Explain photosynthesis in five numbered steps.", maxOutputTokens: 64, callback: probe
            )
            slot.install { operation.cancel() }
            await self.fulfillment(of: [visible], timeout: 90)
            let first = probe.state.read()
            try requireAcceptance(first.updates > 0 && !first.text.isEmpty, .cancellationNotObserved)
            await self.fulfillment(of: [terminal], timeout: 0.5)
            let quiet = probe.state.read()
            try requireAcceptance(quiet.updates == first.updates && quiet.terminalCallbacks == 0,
                                  .cancellationNotObserved)
            let next = try await self.foundationStream(backend, prompt: acceptancePrompt)
            try validateCompletedStream(next)
            return ["cancelledAfterVisibleOutput": true, "callbackQuietObservationMillis": 500,
                    "subsequentRequestCompleted": true,
                    // AppleOperation has no native task-exit acknowledgement.
                    "nativeTaskExitAcknowledged": false]
        }
    }

    func testRealContextOverflowReturnsSafeFailureWithoutOutput() async throws {
        try await acceptanceCase("IOS-FM-06") {
            let (backend, status) = try await self.readyFoundationBackend()
            try requireAcceptance(status.capacity > 0 && status.capacity <= 32_768, .invalidCapacity)
            let prompt = Array(repeating: "word", count: Int(status.capacity) + 512).joined(separator: " ")
            let observed = try await self.foundationStream(backend, prompt: prompt)
            try requireAcceptance(observed.terminalCallbacks == 1 && observed.failure == .contextExceeded &&
                                  !observed.completed && observed.updates == 0, .contextOverflowNotRejected)
            return ["contextExceededRejected": true, "visibleUpdates": observed.updates]
        }
    }
}

/// Actual unsupported hardware and entitlement rejection, intended for the physical iPhone 12.
final class FoundationUnavailableDeviceAcceptanceTests: XCTestCase {
    func testRealUnsupportedDeviceReportsUnavailableStatus() async throws {
        try await acceptanceCase("IOS-FM-NEG-01") {
            let status = try await self.foundationStatus(FoundationModelsBackend(mode: .onDevice))
            try requireAcceptance(status.availability == .unsupportedDevice, .unsupportedDeviceNotReported)
            return ["unsupportedDeviceReported": true, "contextCapacity": Int(status.capacity)]
        }
    }

    func testRealUnsupportedDeviceRejectsGenerationWithoutVisibleOutput() async throws {
        try await acceptanceCase("IOS-FM-NEG-02") {
            let backend = FoundationModelsBackend(mode: .onDevice)
            let status = try await self.foundationStatus(backend)
            try requireAcceptance(status.availability == .unsupportedDevice, .unsupportedDeviceNotReported)
            let observed = try await self.foundationStream(backend, prompt: acceptancePrompt)
            try requireAcceptance(observed.terminalCallbacks == 1 && observed.failure == .unavailable &&
                                  !observed.completed && observed.updates == 0, .unsupportedDeviceNotReported)
            return ["unavailableRejected": true, "visibleUpdates": observed.updates]
        }
    }

    func testRealPccBackendRejectsMissingHostEntitlementWithoutGeneration() async throws {
        try await acceptanceCase("IOS-PCC-NEG-01") {
            let backend = FoundationModelsBackend(mode: .privateCloudCompute)
            let status = try await self.foundationStatus(backend)
            try requireAcceptance(status.availability == .missingEntitlement, .missingEntitlementNotRejected)
            let observed = try await self.foundationStream(backend, prompt: acceptancePrompt)
            try requireAcceptance(observed.terminalCallbacks == 1 && observed.failure == .authenticationFailed &&
                                  !observed.completed && observed.updates == 0, .missingEntitlementNotRejected)
            return ["missingEntitlementRejected": true, "visibleUpdates": observed.updates,
                    "hostEntitlementConfigured": false]
        }
    }
}

private extension XCTestCase {
    func foundationStatus(
        _ backend: FoundationModelsBackend, timeout: TimeInterval = 20
    ) async throws -> StatusObservation {
        let done = expectation(description: "real model status")
        let probe = StatusProbe(done)
        let operation = backend.status(callback: probe)
        await fulfillment(of: [done], timeout: timeout)
        let observed = probe.state.read()
        guard observed.received else { operation.cancel(); throw AcceptanceIssue.callbackTimeout }
        if let failure = observed.failure {
            // Read the native model only after the original backend failure. A preflight
            // native read here could warm metadata and conceal the cold-start failure.
            emitPreflightStatusDiagnostic(failure, backendMode: backend.mode)
            throw AcceptanceIssue.statusFailure
        }
        try requireAcceptance(observed.capacity > 0, .invalidCapacity)
        return observed
    }

    func readyFoundationBackend() async throws -> (FoundationModelsBackend, StatusObservation) {
        let backend = FoundationModelsBackend(mode: .onDevice)
        let started = ProcessInfo.processInfo.systemUptime
        let deadline = started + 30
        var probes = 0
        var transitions = 0
        var previous: AppleAvailability?
        while true {
            let remaining = deadline - ProcessInfo.processInfo.systemUptime
            guard remaining > 0 else {
                emitReadinessPrerequisite(event: "readiness_timeout", availability: previous,
                                         probes: probes, transitions: transitions, started: started)
                throw AcceptanceIssue.modelUnavailable
            }
            // This is a bounded test prerequisite: status probes only, never inference retries.
            // Protocol/status failures propagate immediately with the original diagnostic.
            let status = try await foundationStatus(backend, timeout: min(20, remaining))
            probes += 1
            if status.availability != previous {
                transitions += 1
                emitReadinessPrerequisite(event: "status_transition", availability: status.availability,
                                         probes: probes, transitions: transitions, started: started)
                previous = status.availability
            }
            if status.availability == .available {
                emitReadinessPrerequisite(event: "ready", availability: status.availability,
                                         probes: probes, transitions: transitions, started: started,
                                         capacity: status.capacity)
                return (backend, status)
            }
            guard status.availability == .notReady else {
                emitReadinessPrerequisite(event: "unavailable", availability: status.availability,
                                         probes: probes, transitions: transitions, started: started)
                throw AcceptanceIssue.modelUnavailable
            }
            let delay = min(0.5, max(0, deadline - ProcessInfo.processInfo.systemUptime))
            if delay > 0 { try await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000)) }
        }
    }

    func foundationStream(
        _ backend: FoundationModelsBackend, prompt: String, structured: Bool = false
    ) async throws -> StreamObservation {
        let done = expectation(description: "real native stream terminal")
        let probe = StreamProbe(terminal: done)
        let operation: AppleOperation
        if structured {
            operation = backend.streamStructured(
                prompt: prompt, schemaJson: acceptanceSchema, maxOutputTokens: 64, callback: probe
            )
        } else {
            operation = backend.stream(prompt: prompt, maxOutputTokens: 64, callback: probe)
        }
        await fulfillment(of: [done], timeout: 90)
        let observed = probe.state.read()
        guard observed.terminalCallbacks > 0 else { operation.cancel(); throw AcceptanceIssue.callbackTimeout }
        try await Task.sleep(nanoseconds: 100_000_000)
        return probe.state.read()
    }
}

private func emitReadinessPrerequisite(
    event: String, availability: AppleAvailability?, probes: Int, transitions: Int,
    started: TimeInterval, capacity: Int32? = nil
) {
    var diagnostic: [String: Any] = [
        "schemaVersion": 1,
        "stage": "model_readiness_prerequisite",
        "event": event,
        "probeCount": probes,
        "transitionCount": transitions,
        "elapsedMillis": Int((ProcessInfo.processInfo.systemUptime - started) * 1_000),
        "maximumWaitMillis": 30_000,
        "generationAttempts": 0,
    ]
    if let availability { diagnostic["availability"] = availability.name }
    if let capacity { diagnostic["validatedContextCapacity"] = Int(capacity) }
    guard let data = try? JSONSerialization.data(withJSONObject: diagnostic, options: [.sortedKeys]),
          let text = String(data: data, encoding: .utf8) else { return }
    print("ONDEVICE_AI_ACCEPTANCE_PREREQUISITE " + text)
}

private func emitPreflightStatusDiagnostic(_ failure: FailureReason, backendMode: AppleModelMode) {
    var diagnostic: [String: Any] = [
        "schemaVersion": 1,
        "stage": "preflight_status",
        "failureReason": failure.name,
        "backendMode": backendMode.name,
        "nativeReadOccurredAfterFailure": true,
    ]
    if #available(iOS 26.0, *) {
        let native = SystemLanguageModel.default
        diagnostic["nativeSystemModelContextSize"] = native.contextSize
        let availability: String
        switch native.availability {
        case .available: availability = "available"
        case .unavailable(.deviceNotEligible): availability = "device_not_eligible"
        case .unavailable(.appleIntelligenceNotEnabled): availability = "apple_intelligence_not_enabled"
        case .unavailable(.modelNotReady): availability = "model_not_ready"
        case .unavailable: availability = "unavailable_other"
        }
        diagnostic["nativeSystemModelAvailability"] = availability
        diagnostic["osSupportsFoundationModels"] = true
    } else {
        diagnostic["osSupportsFoundationModels"] = false
    }
    guard let data = try? JSONSerialization.data(withJSONObject: diagnostic, options: [.sortedKeys]),
          let text = String(data: data, encoding: .utf8) else { return }
    print("ONDEVICE_AI_ACCEPTANCE_DIAGNOSTIC " + text)
}

/// Real public Kotlin global API coverage, distinct from native-backend acceptance above.
final class FoundationGlobalDeviceAcceptanceTests: XCTestCase {
    func testRealGlobalLocalOnlyStreamCompletesAndOwnerDrains() async throws {
        try await acceptanceCase("IOS-FM-GLOBAL-01") {
            try await self.withGlobalFoundation { owner in
                let probe = owner.stream(prompt: acceptancePrompt)
                try await probe.waitForCollection()
                try await Task.sleep(nanoseconds: 100_000_000)
                let observed = probe.state.read()
                try validateGlobalCompletion(observed)
                return ["globalApiInitialized": true, "localOnlyPolicy": true,
                        "actualLocalProviderAttempt": true, "visibleUpdates": observed.textUpdates,
                        "completedEvents": observed.completedEvents,
                        "collectionFinishedCallbacks": observed.finishedCallbacks,
                        "outputCharacters": observed.ownerText.utf16.count,
                        "callbackQuietObservationMillis": 100]
            }
        }
    }

    func testRealGlobalVisibleCancellationDrainsAndNextRequestCompletes() async throws {
        try await acceptanceCase("IOS-FM-GLOBAL-02") {
            try await self.withGlobalFoundation { owner in
                let probe = owner.stream(
                    prompt: "Explain photosynthesis in five numbered steps.", cancelOnFirstVisible: true
                )
                try await probe.waitForCollection()
                try await Task.sleep(nanoseconds: 500_000_000)
                let observed = probe.state.read()
                try requireAcceptance(observed.localAttempts == 1 && observed.unexpectedAttempts == 0,
                                      .generationFailure)
                try requireAcceptance(observed.cancellationRequested && observed.textUpdates > 0 &&
                                      observed.outcome == .cancelled && observed.finishedCallbacks == 1,
                                      .cancellationNotObserved)
                try requireAcceptance(observed.completedEvents == 0 && observed.failedEvents == 0 &&
                                      observed.eventsAfterCancellation == 0 && observed.lateCallbacks == 0,
                                      .duplicateOrLateCallback)
                try requireAcceptance(observed.ownerText.isEmpty &&
                                      observed.ownerPublications == observed.publicationsAtCancellation &&
                                      !observed.oversized, .cancellationNotObserved)
                // onFinished is the public collection/lease drain boundary; reuse only afterward.
                let next = owner.stream(prompt: acceptancePrompt)
                try await next.waitForCollection()
                try await Task.sleep(nanoseconds: 100_000_000)
                try validateGlobalCompletion(next.state.read())
                let afterReuse = probe.state.read()
                try requireAcceptance(afterReuse.finishedCallbacks == 1 && afterReuse.lateCallbacks == 0 &&
                                      afterReuse.ownerText.isEmpty && afterReuse.eventsAfterCancellation == 0 &&
                                      afterReuse.ownerPublications == observed.publicationsAtCancellation,
                                      .duplicateOrLateCallback)
                return ["globalApiInitialized": true, "localOnlyPolicy": true,
                        "cancelledAfterVisibleOutput": true, "collectionDrainedBeforeReuse": true,
                        "collectionFinishedCallbacks": observed.finishedCallbacks,
                        "ownerPublicationsAfterCancellation": 0, "callbackQuietObservationMillis": 500,
                        "subsequentActualGlobalRequestCompleted": true,
                        // Collection cleanup is observable; native task/kernel exit is not.
                        "nativeTaskExitAcknowledged": false]
            }
        }
    }

    private func withGlobalFoundation(
        _ body: (GlobalFoundationOwner) async throws -> [String: Any]
    ) async throws -> [String: Any] {
        let (backend, _) = try await readyFoundationBackend()
        let owner = try GlobalFoundationOwner(backend: backend)
        do {
            var metrics = try await body(owner)
            try await owner.closeAndDrain()
            metrics["globalShutdownAfterDrain"] = true
            return metrics
        } catch {
            // Preserve the failed assertion. Never shutdown a runtime with an undrained lease.
            try? await owner.closeAndDrain()
            throw error
        }
    }
}

private struct GlobalStreamObservation {
    var ownerText = ""
    var textUpdates = 0
    var ownerPublications = 0
    var publicationsAtCancellation = 0
    var localAttempts = 0
    var unexpectedAttempts = 0
    var completedEvents = 0
    var failedEvents = 0
    var finishedCallbacks = 0
    var eventsAfterCancellation = 0
    var lateCallbacks = 0
    var oversized = false
    var cancellationRequested = false
    var outcome: AppleStreamOutcome?
}

private final class GlobalStreamProbe: NSObject, AppleStreamObserver {
    let state = LockedValue(GlobalStreamObservation())
    // Separate expectations allow failed-wait cleanup to await drain without re-waiting one object.
    let finished = XCTestExpectation(description: "real global collection finished")
    let cleanupDrained = XCTestExpectation(description: "real global collection cleanup drained")
    private let cancelOnFirstVisible: Bool
    private let cancel: () -> Void

    init(cancelOnFirstVisible: Bool, cancel: @escaping () -> Void) {
        self.cancelOnFirstVisible = cancelOnFirstVisible
        self.cancel = cancel
    }

    func onEvent(event: InferenceEvent) {
        let shouldCancel = state.update { observed -> Bool in
            guard observed.finishedCallbacks == 0 else { observed.lateCallbacks += 1; return false }
            guard !observed.cancellationRequested else {
                observed.eventsAfterCancellation += 1
                return false
            }
            if let started = event as? InferenceEventAttemptStarted {
                if started.attempt.provider.id.value == "apple-on-device" &&
                    started.attempt.provider.location == .onDevice {
                    observed.localAttempts += 1
                } else { observed.unexpectedAttempts += 1 }
            }
            if let update = event as? InferenceEventTextUpdated {
                observed.textUpdates += 1
                guard update.text.utf8.count <= 65_536 else { observed.oversized = true; return false }
                observed.ownerText = update.text
                observed.ownerPublications += 1
                if cancelOnFirstVisible && !update.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    observed.cancellationRequested = true
                    observed.publicationsAtCancellation = observed.ownerPublications
                    observed.ownerText = ""
                    return true
                }
            }
            if let completed = event as? InferenceEventCompleted {
                observed.completedEvents += 1
                guard completed.response.text.utf8.count <= 65_536 else {
                    observed.oversized = true
                    return false
                }
                observed.ownerText = completed.response.text
                observed.ownerPublications += 1
            }
            if event is InferenceEventFailed || event is InferenceEventAttemptFailed {
                observed.failedEvents += 1
            }
            return false
        }
        if shouldCancel { cancel() }
    }

    func onFinished(outcome: AppleStreamOutcome) {
        let first = state.update { observed -> Bool in
            observed.finishedCallbacks += 1
            if observed.finishedCallbacks > 1 { observed.lateCallbacks += 1; return false }
            observed.outcome = outcome
            return true
        }
        if first { finished.fulfill(); cleanupDrained.fulfill() }
    }

    func waitForCollection() async throws {
        let result = await XCTWaiter.fulfillment(of: [finished], timeout: 90)
        try requireAcceptance(result == .completed, .callbackTimeout)
        try requireAcceptance(state.read().finishedCallbacks == 1, .duplicateOrLateCallback)
    }
}

private final class GlobalFoundationOwner {
    private let bridge = AppleAiStream()
    private var probes: [GlobalStreamProbe] = []
    private var slots: [CancellationSlot] = []
    private var shutDown = false

    init(backend: FoundationModelsBackend) throws {
        // Never take ownership of another test/application's existing global configuration.
        try requireAcceptance(!OnDeviceAi.shared.isInitialized, .unexpectedHarnessFailure)
        let provider = AppleProvider(backend: backend, bufferCapacity: 64, maximumResponseCharacters: 65_536)
        OnDeviceAi.shared.initialize(
            provider: provider, maxOutputTokens: 64,
            policy: RoutingPolicyKt.localOnly(maxAttempts: 1, safetyMarginTokens: 64)
        )
    }

    func stream(prompt: String, cancelOnFirstVisible: Bool = false) -> GlobalStreamProbe {
        let slot = CancellationSlot()
        let probe = GlobalStreamProbe(cancelOnFirstVisible: cancelOnFirstVisible, cancel: { slot.cancel() })
        probes.append(probe)
        slots.append(slot)
        let operation = bridge.stream(prompt: prompt, observer: probe)
        slot.install { operation.cancel() }
        return probe
    }

    func closeAndDrain() async throws {
        guard !shutDown else { return }
        bridge.close()
        let pending = probes.filter { $0.state.read().finishedCallbacks == 0 }
        if !pending.isEmpty {
            let result = await XCTWaiter.fulfillment(of: pending.map(\.cleanupDrained), timeout: 30)
            try requireAcceptance(result == .completed, .callbackTimeout)
        }
        try requireAcceptance(probes.allSatisfy { $0.state.read().finishedCallbacks == 1 },
                              .duplicateOrLateCallback)
        slots.forEach { $0.clear() }
        OnDeviceAi.shared.shutdown()
        shutDown = true
        try requireAcceptance(!OnDeviceAi.shared.isInitialized && bridge.isClosed, .unexpectedHarnessFailure)
    }
}

private func validateGlobalCompletion(_ observed: GlobalStreamObservation) throws {
    try requireAcceptance(observed.localAttempts == 1 && observed.unexpectedAttempts == 0 &&
                          observed.failedEvents == 0, .generationFailure)
    try requireAcceptance(observed.outcome == .completed && observed.completedEvents == 1 &&
                          observed.finishedCallbacks == 1, .missingCompletion)
    try requireAcceptance(observed.lateCallbacks == 0 && observed.eventsAfterCancellation == 0,
                          .duplicateOrLateCallback)
    try requireAcceptance(observed.textUpdates > 0 &&
                          !observed.ownerText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                          .missingVisibleOutput)
    try requireAcceptance(!observed.oversized, .outputBoundExceeded)
}
