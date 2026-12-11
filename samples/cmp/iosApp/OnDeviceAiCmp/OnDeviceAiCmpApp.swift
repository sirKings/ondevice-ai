import SwiftUI
import CmpSample

@main
struct OnDeviceAiCmpApp: App {
    @Environment(\.scenePhase) private var scenePhase

    init() {
        // This Kotlin entry point calls OnDeviceAi.initialize(...) exactly once.
        let slowScriptedTestMode = ProcessInfo.processInfo.arguments.contains("--sample-slow-stream")
        let useScriptedDemo = ProcessInfo.processInfo.arguments.contains("--sample-scripted")
        MainViewControllerKt.initializeCmpSample(useScriptedDemo: useScriptedDemo, slowScriptedTestMode: slowScriptedTestMode)
    }

    var body: some Scene {
        WindowGroup {
            ComposeScreen()
                .ignoresSafeArea()
                .onChange(of: scenePhase) { _, phase in
                    if phase != .active { MainViewControllerKt.stopCmpSample() }
                }
        }
    }
}

private struct ComposeScreen: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.mainViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}

    static func dismantleUIViewController(_ uiViewController: UIViewController, coordinator: ()) {
        MainViewControllerKt.stopCmpSample()
    }
}
