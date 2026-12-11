import ConsumerCore
import UIKit
import Dispatch
import Darwin

@main
final class ConsumerAppDelegate: UIResponder, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        configurationForConnecting connectingSceneSession: UISceneSession,
        options: UIScene.ConnectionOptions
    ) -> UISceneConfiguration {
        let configuration = UISceneConfiguration(name: "Consumer", sessionRole: connectingSceneSession.role)
        configuration.delegateClass = ConsumerSceneDelegate.self
        return configuration
    }
}

final class ConsumerSceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private var started = false

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options: UIScene.ConnectionOptions) {
        guard let scene = scene as? UIWindowScene else { return }
        let controller = UIViewController()
        controller.view.backgroundColor = .systemBackground
        let label = UILabel()
        label.text = "Checking the local Apple model…"
        label.translatesAutoresizingMaskIntoConstraints = false
        controller.view.addSubview(label)
        NSLayoutConstraint.activate([
            label.centerXAnchor.constraint(equalTo: controller.view.centerXAnchor),
            label.centerYAnchor.constraint(equalTo: controller.view.centerYAnchor),
        ])
        let window = UIWindow(windowScene: scene)
        window.rootViewController = controller
        self.window = window
        window.makeKeyAndVisible()
    }

    func sceneDidBecomeActive(_ scene: UIScene) {
        guard !started else { return }
        started = true
        guard let modelPath = Bundle.main.url(forResource: "tokens", withExtension: "onnx")?.path else {
            print("KMP_IOS_APPLE_MODEL_CONSUMER_FAIL")
            fflush(stdout)
            exit(2)
        }
        Task {
            let code: Int32 = await withCheckedContinuation { continuation in
                // Test-only runBlocking entry points run off the UI thread.
                // UIKit keeps its normal application/main run loop alive.
                DispatchQueue.global(qos: .userInitiated).async {
                    let baseline = IosConsumerKt.runAcceptance(modelPath: modelPath)
                    print(baseline)
                    fflush(stdout)
                    guard baseline == "KMP_IOS_NATIVE_CONSUMER_PASS" else {
                        continuation.resume(returning: 1)
                        return
                    }
                    let result = AppleModelConsumerKt.runAppleModelAcceptance()
                    print(result)
                    fflush(stdout)
                    continuation.resume(returning: result == "KMP_IOS_APPLE_MODEL_CONSUMER_PASS" ? 0 : 1)
                }
            }
            exit(code)
        }
    }
}
