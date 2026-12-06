// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "OnDeviceAIApple",
    platforms: [.iOS(.v17)],
    products: [
        .library(name: "OnDeviceAIApple", targets: ["OnDeviceAIApple"]),
        .library(name: "OnDeviceAILiteRT", targets: ["OnDeviceAILiteRT"]),
        .library(name: "OnDeviceAIOnnx", targets: ["OnDeviceAIOnnx"]),
    ],
    targets: [
        .binaryTarget(name: "OnDeviceAI", path: "Frameworks/OnDeviceAI.xcframework"),
        .binaryTarget(name: "onnxruntime", path: "Frameworks/onnxruntime.xcframework"),
        // Official v0.20.0 artifact: ARM64 iOS devices and ARM64 simulators.
        .binaryTarget(
            name: "CLiteRTLM",
            url: "https://github.com/google-ai-edge/LiteRT-LM/releases/download/v0.20.0/CLiteRTLM.xcframework.zip",
            checksum: "ae6b2b2ea3e46964152110ad5bd64b754f39273add2eb4cc417bbbbd72c5e6e7"
        ),
        .target(name: "OnDeviceAIConstraints", dependencies: ["OnDeviceAI"]),
        .target(name: "OnDeviceAIApple", dependencies: ["OnDeviceAI", "OnDeviceAIConstraints"]),
        .target(name: "OnDeviceAILiteRT", dependencies: ["OnDeviceAI", "CLiteRTLM", "OnDeviceAIConstraints"]),
        .target(name: "COnnxBridge", dependencies: ["onnxruntime"], publicHeadersPath: "include",
                linkerSettings: [.linkedLibrary("c++"), .linkedFramework("Foundation"),
                                 .linkedFramework("CoreML"), .linkedFramework("Accelerate")]),
        .target(name: "OnDeviceAIOnnx", dependencies: ["OnDeviceAI", "COnnxBridge"], resources: [.copy("Resources")]),
        .testTarget(name: "OnDeviceAIAppleTests", dependencies: ["OnDeviceAIApple", "OnDeviceAIConstraints"]),
        .testTarget(name: "OnDeviceAILiteRTTests", dependencies: ["OnDeviceAILiteRT", "OnDeviceAIConstraints"]),
        .testTarget(name: "OnDeviceAIOnnxTests", dependencies: ["OnDeviceAIOnnx", "OnDeviceAILiteRT"], resources: [.copy("Fixtures")]),
    ],
    // Kotlin's Objective-C callback protocols are not Sendable. The bridge explicitly
    // synchronizes operation ownership, and each native stream serializes callbacks.
    swiftLanguageModes: [.v5]
)
