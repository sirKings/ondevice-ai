// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "OnDeviceAIApple",
    platforms: [.iOS(.v17)],
    products: [.library(name: "OnDeviceAIApple", targets: ["OnDeviceAIApple"])],
    targets: [
        .binaryTarget(name: "OnDeviceAI", path: "Frameworks/OnDeviceAI.xcframework"),
        .target(name: "OnDeviceAIApple", dependencies: ["OnDeviceAI"]),
        .testTarget(name: "OnDeviceAIAppleTests", dependencies: ["OnDeviceAIApple"]),
    ],
    // Kotlin's Objective-C callback protocols are not Sendable. The bridge explicitly
    // synchronizes operation ownership, and each native stream serializes callbacks.
    swiftLanguageModes: [.v5]
)
