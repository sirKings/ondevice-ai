import Foundation
import FoundationModels
import OnDeviceAI
import OnDeviceAIConstraints

/// Native Foundation Models integration for the shared Kotlin provider.
///
/// Every generation uses a fresh session, with no hidden conversation history or
/// implicit provider switching. PCC needs the host application's managed entitlement.
/// Pass `privateCloudComputeEntitlementGranted: true` only after configuring that
/// entitlement; the flag cannot grant access that Apple has not assigned.
/// A status check may prepare local model resources when native availability is ready
/// but context metadata is uninitialized. This generates no text. Its 30-second
/// preparation deadline is cooperative; synchronous OS work cannot be interrupted.
public final class FoundationModelsBackend: NSObject, AppleStructuredBackend {
    public let mode: AppleModelMode
    private let entitlementGranted: Bool

    public init(mode: AppleModelMode, privateCloudComputeEntitlementGranted: Bool = false) {
        self.mode = mode
        self.entitlementGranted = privateCloudComputeEntitlementGranted
        super.init()
    }

    public func status(callback: AppleStatusCallback) -> AppleOperation {
        startTask {
            do {
                let status = try await self.readStatus()
                try Task.checkCancellation()
                callback.onStatus(availability: status.availability, contextWindowTokens: status.capacity)
            } catch {
                if !Task.isCancelled { callback.onFailure(reason: safeFailureReason(error)) }
            }
        }
    }

    public func countTokens(prompt: String, callback: AppleTokenCountCallback) -> AppleOperation {
        startTask {
            do {
                let status = try await self.readStatus()
                try requireAvailable(status.availability)
                let count: Int
                let exact: Bool
                if self.mode == .onDevice, #available(iOS 26.4, macOS 26.4, *) {
                    count = try await SystemLanguageModel.default.tokenCount(for: prompt)
                    exact = true
                } else {
                    // PCC has no public token-counting API in the pinned SDK. Older
                    // on-device APIs also lack it. Keep conservative estimates explicit.
                    count = estimatedInputTokens(prompt)
                    exact = false
                }
                guard let bounded = Int32(exactly: count), bounded >= 0 else {
                    throw NativeFailure(reason: .invalidRequest)
                }
                try Task.checkCancellation()
                callback.onCount(tokens: bounded, exact: exact)
            } catch {
                if !Task.isCancelled { callback.onFailure(reason: safeFailureReason(error)) }
            }
        }
    }

    public func stream(prompt: String, maxOutputTokens: Int32, callback: AppleStreamCallback) -> AppleOperation {
        startTask {
            do {
                guard maxOutputTokens > 0 else { throw NativeFailure(reason: .invalidRequest) }
                let status = try await self.readStatus()
                try requireAvailable(status.availability)
                try Task.checkCancellation()

                if self.mode == .onDevice, #available(iOS 26.0, macOS 26.0, *) {
                    let session = LanguageModelSession(model: SystemLanguageModel.default)
                    try await self.forward(session: session, prompt: prompt, maxOutputTokens: maxOutputTokens, callback: callback)
                } else if self.mode == .privateCloudCompute, #available(iOS 27.0, macOS 27.0, *) {
                    let session = LanguageModelSession(model: PrivateCloudComputeLanguageModel())
                    try await self.forward(session: session, prompt: prompt, maxOutputTokens: maxOutputTokens, callback: callback)
                } else {
                    throw NativeFailure(reason: .unavailable)
                }
            } catch {
                if !Task.isCancelled { callback.onFailure(reason: safeFailureReason(error)) }
            }
        }
    }

    public func checkSchema(schemaJson: String, callback: AppleSchemaCallback) -> AppleOperation {
        startTask {
            do {
                _ = try self.prepareSchema(schemaJson)
                try Task.checkCancellation()
                callback.onSupported()
            } catch let failure as NativeConstraintFailure {
                if !Task.isCancelled { callback.onUnsupported(reason: failure.reason) }
            } catch {
                if !Task.isCancelled { callback.onFailure(reason: safeFailureReason(error)) }
            }
        }
    }

    public func countStructuredTokens(prompt: String, schemaJson: String, callback: AppleTokenCountCallback) -> AppleOperation {
        startTask {
            do {
                _ = try self.prepareSchema(schemaJson)
                let status = try await self.readStatus()
                try requireAvailable(status.availability)
                let count = try estimatedStructuredTokens(prompt: prompt, schemaJson: schemaJson)
                try Task.checkCancellation()
                callback.onCount(tokens: count, exact: false)
            } catch {
                if !Task.isCancelled { callback.onFailure(reason: safeFailureReason(error)) }
            }
        }
    }

    public func streamStructured(prompt: String, schemaJson: String, maxOutputTokens: Int32, callback: AppleStreamCallback) -> AppleOperation {
        startTask {
            do {
                guard maxOutputTokens > 0 else { throw NativeFailure(reason: .invalidRequest) }
                let prepared = try self.prepareSchema(schemaJson)
                let status = try await self.readStatus()
                try requireAvailable(status.availability)
                try Task.checkCancellation()
                if self.mode == .onDevice, #available(iOS 26.0, macOS 26.0, *) {
                    let schema = try foundationModelSchema(prepared, supportsNull: Self.supportsNull)
                    let session = LanguageModelSession(model: SystemLanguageModel.default)
                    try await self.forwardStructured(session: session, schema: schema, prompt: prompt, maxOutputTokens: maxOutputTokens, callback: callback)
                } else if self.mode == .privateCloudCompute, #available(iOS 27.0, macOS 27.0, *) {
                    let schema = try foundationModelSchema(prepared, supportsNull: true)
                    let session = LanguageModelSession(model: PrivateCloudComputeLanguageModel())
                    try await self.forwardStructured(session: session, schema: schema, prompt: prompt, maxOutputTokens: maxOutputTokens, callback: callback)
                } else { throw NativeFailure(reason: .unavailable) }
            } catch {
                if !Task.isCancelled { callback.onFailure(reason: safeFailureReason(error)) }
            }
        }
    }

    private static var supportsNull: Bool {
        if #available(iOS 26.4, macOS 26.4, *) { return true }
        return false
    }

    private func prepareSchema(_ json: String) throws -> NativeConstraintSchema {
        let parsed = try NativeConstraintSchema(json: json)
        if mode == .privateCloudCompute {
            guard entitlementGranted else { throw NativeConstraintFailure(.unavailableBackend) }
            guard #available(iOS 27.0, macOS 27.0, *) else { throw NativeConstraintFailure(.unavailableBackend) }
        } else {
            guard #available(iOS 26.0, macOS 26.0, *) else { throw NativeConstraintFailure(.unavailableBackend) }
        }
        if #available(iOS 26.0, macOS 26.0, *) {
            do { _ = try foundationModelSchema(parsed, supportsNull: Self.supportsNull) }
            catch let failure as NativeConstraintFailure { throw failure }
            catch { throw NativeConstraintFailure(.unsupportedShape) }
        }
        return parsed
    }

    private func readStatus() async throws -> NativeStatus {
        try Task.checkCancellation()
        if mode == .onDevice {
            guard #available(iOS 26.0, macOS 26.0, *) else {
                return NativeStatus(availability: .unsupportedDevice, capacity: 4_096)
            }
            let model = SystemLanguageModel.default
            return try await onDeviceModelStatus(
                availability: {
                    switch model.availability {
                    case .available: return .available
                    case .unavailable(.deviceNotEligible): return .unsupportedDevice
                    case .unavailable(.appleIntelligenceNotEnabled): return .notEnabled
                    case .unavailable(.modelNotReady): return .notReady
                    case .unavailable: return .notReady
                    }
                },
                contextSize: { model.contextSize },
                prepare: {
                    let session = LanguageModelSession(model: model)
                    session.prewarm(promptPrefix: nil)
                    return session
                }
            )
        }

        guard entitlementGranted else {
            return NativeStatus(availability: .missingEntitlement, capacity: 32_768)
        }
        guard #available(iOS 27.0, macOS 27.0, *) else {
            return NativeStatus(availability: .unsupportedDevice, capacity: 32_768)
        }
        let model = PrivateCloudComputeLanguageModel()
        switch model.availability {
        case .unavailable(.deviceNotEligible):
            return NativeStatus(availability: .unsupportedDevice, capacity: 32_768)
        case .unavailable:
            return NativeStatus(availability: .notReady, capacity: 32_768)
        case .available:
            if model.quotaUsage.isLimitReached {
                return NativeStatus(availability: .quotaExhausted, capacity: 32_768)
            }
            return NativeStatus(availability: .available, capacity: try boundedCapacity(await model.contextSize))
        }
    }

    @available(iOS 26.0, macOS 26.0, *)
    private func forward(
        session: LanguageModelSession,
        prompt: String,
        maxOutputTokens: Int32,
        callback: AppleStreamCallback
    ) async throws {
        let options = GenerationOptions(maximumResponseTokens: Int(maxOutputTokens))
        for try await snapshot in session.streamResponse(to: prompt, options: options) {
            try Task.checkCancellation()
            callback.onSnapshot(text: snapshot.content)
        }
        try Task.checkCancellation()
        if #available(iOS 27.0, macOS 27.0, *) {
            let usage = session.usage
            guard let input = Int32(exactly: usage.input.totalTokenCount),
                  let output = Int32(exactly: usage.output.totalTokenCount),
                  input >= 0, output >= 0 else {
                throw NativeFailure(reason: .protocolViolation)
            }
            callback.onCompleted(inputTokens: input, outputTokens: output)
        } else {
            callback.onCompleted(inputTokens: -1, outputTokens: -1)
        }
    }

    @available(iOS 26.0, macOS 26.0, *)
    private func forwardStructured(
        session: LanguageModelSession,
        schema: GenerationSchema,
        prompt: String,
        maxOutputTokens: Int32,
        callback: AppleStreamCallback
    ) async throws {
        let stream = session.streamResponse(to: prompt, schema: schema, includeSchemaInPrompt: true, options: GenerationOptions(maximumResponseTokens: Int(maxOutputTokens)))
        for try await snapshot in stream {
            try Task.checkCancellation()
            callback.onSnapshot(text: snapshot.rawContent.jsonString)
        }
        let final = try await stream.collect()
        try Task.checkCancellation()
        callback.onSnapshot(text: try completeStructuredJSON(final.rawContent))
        if #available(iOS 27.0, macOS 27.0, *) {
            let usage = final.usage
            guard let input = Int32(exactly: usage.input.totalTokenCount),
                  let output = Int32(exactly: usage.output.totalTokenCount), input >= 0, output >= 0 else {
                throw NativeFailure(reason: .protocolViolation)
            }
            callback.onCompleted(inputTokens: input, outputTokens: output)
        } else { callback.onCompleted(inputTokens: -1, outputTokens: -1) }
    }
}

/// Convenience construction for Swift hosts; Kotlin callers use `AppleProvider` directly.
public enum AppleProviders {
    public static func onDevice() -> AppleProvider {
        AppleProvider(
            backend: FoundationModelsBackend(mode: .onDevice),
            bufferCapacity: 8,
            maximumResponseCharacters: 262_144
        )
    }

    public static func privateCloudCompute(entitlementGranted: Bool) -> AppleProvider {
        AppleProvider(
            backend: FoundationModelsBackend(
                mode: .privateCloudCompute,
                privateCloudComputeEntitlementGranted: entitlementGranted
            ),
            bufferCapacity: 8,
            maximumResponseCharacters: 262_144
        )
    }
}

internal struct NativeStatus {
    let availability: AppleAvailability
    let capacity: Int32
}

internal struct NativeFailure: Error {
    let reason: FailureReason
}

/// Status can prepare local resources only after native availability reports available.
/// The placeholder is used only for unavailable DTOs, never an available model budget.
internal func onDeviceModelStatus(
    availability: () -> AppleAvailability,
    contextSize: () -> Int,
    prepare: () async throws -> AnyObject
) async throws -> NativeStatus {
    do {
        switch try await prepareAppleModelCapacity(available: AppleAvailability.available,
                                                   availability: availability, contextSize: contextSize, prepare: prepare) {
        case .ready(let capacity): return NativeStatus(availability: .available, capacity: capacity)
        case .unavailable(let state): return NativeStatus(availability: state, capacity: 4_096)
        case .notReady: return NativeStatus(availability: .notReady, capacity: 4_096)
        }
    } catch is AppleModelCapacityError {
        throw NativeFailure(reason: .protocolViolation)
    }
}

private final class TaskOperation: NSObject, AppleOperation {
    private let task: Task<Void, Never>

    init(task: Task<Void, Never>) { self.task = task }

    func cancel() { task.cancel() }
}

private func startTask(_ operation: @escaping () async -> Void) -> AppleOperation {
    TaskOperation(task: Task { await operation() })
}

private func boundedCapacity(_ value: Int) throws -> Int32 {
    guard let result = Int32(exactly: value), result > 0 else {
        throw NativeFailure(reason: .protocolViolation)
    }
    return result
}

private func requireAvailable(_ availability: AppleAvailability) throws {
    if availability == .available { return }
    if availability == .missingEntitlement { throw NativeFailure(reason: .authenticationFailed) }
    if availability == .quotaExhausted { throw NativeFailure(reason: .quotaExhausted) }
    throw NativeFailure(reason: .unavailable)
}

// Byte-count estimates deliberately overestimate typical text; they are not a
// formal tokenizer bound. The router retains its configurable framing margin.
internal func estimatedInputTokens(_ prompt: String) -> Int { prompt.utf8.count }

internal func safeFailureReason(_ error: Error) -> FailureReason {
    if error is NativeConstraintFailure { return .invalidRequest }
    if let failure = error as? NativeFailure { return failure.reason }
    if error is URLError { return .network }

    if #available(iOS 27.0, macOS 27.0, *) {
        if let failure = error as? PrivateCloudComputeLanguageModel.Error {
            switch failure {
            case .networkFailure: return .network
            case .quotaLimitReached: return .quotaExhausted
            case .serviceUnavailable: return .unavailable
            @unknown default: return .protocolViolation
            }
        }
        if error is SystemLanguageModel.Error { return .unavailable }
        if let failure = error as? LanguageModelError {
            switch failure {
            case .contextSizeExceeded: return .contextExceeded
            case .rateLimited: return .rateLimited
            case .guardrailViolation, .refusal: return .blocked
            case .unsupportedCapability, .unsupportedTranscriptContent,
                 .unsupportedGenerationGuide, .unsupportedLanguageOrLocale: return .invalidRequest
            case .timeout: return .unavailable
            @unknown default: return .protocolViolation
            }
        }
        if error is LanguageModelSession.Error { return .invalidRequest }
    }
    if #available(iOS 26.0, macOS 26.0, *), let failure = error as? LanguageModelSession.GenerationError {
        switch failure {
        case .exceededContextWindowSize: return .contextExceeded
        case .assetsUnavailable: return .unavailable
        case .guardrailViolation, .refusal: return .blocked
        case .unsupportedGuide, .unsupportedLanguageOrLocale: return .invalidRequest
        case .decodingFailure: return .invalidOutput
        case .rateLimited: return .rateLimited
        case .concurrentRequests: return .invalidRequest
        @unknown default: return .protocolViolation
        }
    }
    // Preserve privacy and prevent retrying unknown authorization/configuration errors.
    return .protocolViolation
}
