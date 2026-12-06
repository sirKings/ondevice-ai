import Foundation
import OnDeviceAI
import SwiftUI

/// The application owns each request. The SDK's terminal callback runs only after cancellation drains.
@MainActor
final class ChatModel: NSObject, ObservableObject, AppleStreamObserver {
    @Published var prompt = ""
    @Published private(set) var response = ""
    @Published private(set) var status = "Ready"
    @Published private(set) var notice: String?
    @Published private(set) var isRunning = false

    private let startStream: (String, AppleStreamObserver) -> AppleStreamOperation
    private var operation: AppleStreamOperation?

    override convenience init() {
        let stream = AppleAiStream()
        self.init(startStream: { stream.stream(prompt: $0, observer: $1) })
    }

    init(startStream: @escaping (String, AppleStreamObserver) -> AppleStreamOperation) {
        self.startStream = startStream
        super.init()
    }

    var canSend: Bool {
        !isRunning && !prompt.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && prompt.count <= 2_000
    }

    func send() {
        guard canSend else { return }
        response = ""
        notice = nil
        status = "Generating…"
        isRunning = true
        operation = startStream(prompt.trimmingCharacters(in: .whitespacesAndNewlines), self)
    }

    func stop() {
        guard isRunning else { return }
        status = "Stopping…"
        operation?.cancel()
        // Keep Send disabled until onFinished confirms that the collector has drained.
    }

    nonisolated func onEvent(event: InferenceEvent) {
        MainActor.assumeIsolated {
            if let update = event as? InferenceEventTextUpdated { response = update.text }
            if let complete = event as? InferenceEventCompleted { response = complete.response.text }
            if let failure = event as? InferenceEventFailed {
                response = ""
                notice = Self.message(for: failure.error)
            }
        }
    }

    nonisolated func onFinished(outcome: AppleStreamOutcome) {
        MainActor.assumeIsolated {
            operation = nil
            isRunning = false
            switch outcome {
            case .completed: status = "Complete"
            case .cancelled:
                response = ""
                status = "Stopped"
            default:
                response = ""
                status = "Could not complete"
                if notice == nil { notice = "The request could not complete. Please try again." }
            }
        }
    }

    static func message(for error: InferenceFailure) -> String {
        if let rejected = error as? InferenceFailureNoEligibleProvider,
           rejected.rejections.contains(where: { $0.reason == .contextExceeded }) {
            return "Try a shorter prompt so it fits the model's context window."
        }
        if error is InferenceFailureNoEligibleProvider {
            return "Apple Intelligence is unavailable. Check device support, language and Apple Intelligence settings."
        }
        if let provider = error as? InferenceFailureProvider {
            switch provider.failure.reason {
            case .contextExceeded: return "Try a shorter prompt so it fits the model's context window."
            case .blocked: return "This request could not be answered. Try another prompt."
            case .unavailable: return "The local model is unavailable. Please try again later."
            case .rateLimited, .quotaExhausted: return "The model is busy. Please wait and try again."
            default: break
            }
        }
        return "The request could not complete. Please try again."
    }
}
