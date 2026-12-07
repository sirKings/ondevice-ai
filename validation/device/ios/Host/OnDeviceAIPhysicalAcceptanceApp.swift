import SwiftUI
import UIKit

/// XCTest owns the SDK imports and model work; the host links no Kotlin framework.
@main
struct OnDeviceAIPhysicalAcceptanceApp: App {
    var body: some Scene {
        WindowGroup {
            VStack(spacing: 12) {
                Text("OnDevice AI acceptance")
                    .font(.title2)
                Text("The selected XCTest cases run the real native backends.")
                    .multilineTextAlignment(.center)
            }
            .padding()
            .onAppear { UIApplication.shared.isIdleTimerDisabled = true }
            .onDisappear { UIApplication.shared.isIdleTimerDisabled = false }
        }
    }
}
