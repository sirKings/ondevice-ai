// swift-tools-version: 6.0
import PackageDescription

// Prebuilt artifacts are resolved from the versioned GitHub release assets.
let package = Package(name: "OnDeviceAIApple", platforms: [.iOS(.v17)], products: [
    .library(name: "OnDeviceAIApple", targets: ["OnDeviceAIApple"]),
    .library(name: "OnDeviceAILiteRT", targets: ["OnDeviceAILiteRT"]),
    .library(name: "OnDeviceAIOnnx", targets: ["OnDeviceAIOnnx"]),
    .library(name: "OnDeviceAINotices", targets: ["OnDeviceAINotices"]),
], targets: [
    .binaryTarget(name: "OnDeviceAI", url: "https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha2/OnDeviceAI.xcframework.zip", checksum: "b5bd82fc88dba158c1e963c33b86d97d70edf839b11009f647dded59b3894571"),
    .binaryTarget(name: "onnxruntime", url: "https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha1/onnxruntime.xcframework.zip", checksum: "c0be787ef509d06261f0e5232a381de577f38a5ea60d7d9810ed014c99e90142"),
    .binaryTarget(name: "CLiteRTLM", url: "https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha1/CLiteRTLM.xcframework.zip", checksum: "ae6b2b2ea3e46964152110ad5bd64b754f39273add2eb4cc417bbbbd72c5e6e7"),
    .target(name: "OnDeviceAINotices", path: "apple/Sources/OnDeviceAINotices", resources: [.copy("Resources/NoticeEvidence")]),
    .target(name: "OnDeviceAIConstraints", dependencies: ["OnDeviceAI", "OnDeviceAINotices"], path: "apple/Sources/OnDeviceAIConstraints"),
    .target(name: "OnDeviceAIApple", dependencies: ["OnDeviceAI", "OnDeviceAIConstraints", "OnDeviceAINotices"], path: "apple/Sources/OnDeviceAIApple"),
    .target(name: "OnDeviceAILiteRT", dependencies: ["OnDeviceAI", "CLiteRTLM", "OnDeviceAIConstraints", "OnDeviceAINotices"], path: "apple/Sources/OnDeviceAILiteRT"),
    .target(name: "COnnxBridge", dependencies: ["onnxruntime"], path: "apple/Sources/COnnxBridge", publicHeadersPath: "include", linkerSettings: [.linkedLibrary("c++"), .linkedFramework("Foundation"), .linkedFramework("CoreML"), .linkedFramework("Accelerate")]),
    .target(name: "OnDeviceAIOnnx", dependencies: ["OnDeviceAI", "COnnxBridge", "OnDeviceAINotices"], path: "apple/Sources/OnDeviceAIOnnx", resources: [.copy("Resources")]),
], swiftLanguageModes: [.v5])
