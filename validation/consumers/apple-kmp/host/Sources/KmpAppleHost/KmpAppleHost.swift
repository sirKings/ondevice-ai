import Foundation
import OnDeviceAI
import OnDeviceAIApple
import OnDeviceAINotices

/// Compile-only Swift entry point for an application that owns the Kotlin umbrella.
/// No stream, status probe, token count, model loading or generation is started here.
public final class KmpAppleHost {
    public let provider: AppleProvider
    public let runtime: KmpApplicationRuntime
    public let callback = KmpHostStreamObserver()
    public let streamBridge = AppleAiStream()
    public var noticeDirectoryURL: URL { OnDeviceAINotices.directoryURL }

    public init() {
        provider = AppleProviders.onDevice()
        runtime = KmpApplicationRuntime(provider: provider)
        precondition(runtime.hasSameProvider(candidate: provider))
        precondition((runtime.provider as AnyObject) === provider)

        // These types are shared with common Kotlin through one app-owned core module.
        let _: InferenceProvider = provider
        let _: ChatSession = runtime.session
        let _: StructuredAi = runtime.structured
        let _: OfflineRetriever = runtime.retriever
        let _: RagAi = runtime.rag
        let _: AppleStreamObserver = callback
    }

    /// The direct Swift global and common Kotlin global resolve to the same runtime.
    public func initializeGlobalWithoutInference() {
        precondition(!OnDeviceAi.shared.isInitialized && !runtime.isGlobalInitialized)
        runtime.initializeGlobal()
        precondition(OnDeviceAi.shared.isInitialized && runtime.isGlobalInitialized)
    }

    /// Valid after requests have drained; this fixture never starts any requests.
    public func shutdownIdleGlobal() {
        streamBridge.close()
        runtime.shutdownIdleGlobal()
        precondition(!OnDeviceAi.shared.isInitialized && !runtime.isGlobalInitialized)
    }
}

/// Checks that the shared Kotlin callback consumes the same core event type in Swift.
public final class KmpHostStreamObserver: NSObject, AppleStreamObserver {
    public private(set) var lastEvent: InferenceEvent?
    public private(set) var outcome: AppleStreamOutcome?

    public func onEvent(event: InferenceEvent) {
        lastEvent = event
    }

    public func onFinished(outcome: AppleStreamOutcome) {
        self.outcome = outcome
    }
}
