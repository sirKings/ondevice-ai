// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "OnDeviceAIEmbeddingValidation",
    platforms: [.iOS(.v17)],
    dependencies: [
        .package(name: "OnDeviceAIApple", path: "../../../apple"),
    ],
    targets: [
        .testTarget(
            name: "TrainedEmbeddingAcceptanceTests",
            dependencies: [.product(name: "OnDeviceAIOnnx", package: "OnDeviceAIApple")],
            resources: [.copy("build/Assets")]
        ),
    ],
    // The Kotlin Objective-C callback protocols are synchronized by their native owner.
    swiftLanguageModes: [.v5]
)
