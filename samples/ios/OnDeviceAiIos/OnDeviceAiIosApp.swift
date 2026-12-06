import OnDeviceAI
import OnDeviceAIApple
import SwiftUI

@main
struct OnDeviceAiIosApp: App {
    @StateObject private var chat: ChatModel
    private let mode: SampleMode

    init() {
        let mode = SampleMode(arguments: ProcessInfo.processInfo.arguments)
        let provider: AppleProvider
        switch mode {
        case .apple:
            provider = AppleProviders.onDevice()
        case .scripted, .unavailable:
            provider = AppleProvider(
                backend: ScriptedBackend(unavailable: mode == .unavailable),
                bufferCapacity: 8,
                maximumResponseCharacters: 262_144
            )
        }

        // Initialize once. This registers a local provider; it never loads or downloads a model.
        OnDeviceAi.shared.initialize(
            provider: provider,
            maxOutputTokens: 128,
            policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
        )
        self.mode = mode
        _chat = StateObject(wrappedValue: ChatModel())
    }

    var body: some Scene {
        WindowGroup { ChatView(chat: chat, mode: mode) }
    }
}

enum SampleMode: Equatable {
    case apple, scripted, unavailable

    init(arguments: [String]) {
        #if DEBUG
        if arguments.contains("--unavailable") { self = .unavailable; return }
        if arguments.contains("--scripted") { self = .scripted; return }
        #endif
        self = .apple
    }

    var title: String {
        switch self {
        case .apple: return "Apple on-device"
        case .scripted: return "Scripted offline example"
        case .unavailable: return "Unavailable test fixture"
        }
    }

    var detail: String {
        switch self {
        case .apple:
            return "Uses Apple's local Foundation Models on an eligible device with Apple Intelligence enabled."
        case .scripted:
            return "Fixed example text, with no model inference or network requests."
        case .unavailable:
            return "Explicit test mode. This provider always reports unavailable."
        }
    }
}
