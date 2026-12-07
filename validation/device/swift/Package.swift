// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "OnDeviceAIDeviceAcceptance",
    platforms: [.iOS(.v17)],
    dependencies: [.package(name: "OnDeviceAIApple", path: "../../../apple")],
    targets: [
        .testTarget(
            name: "OnDeviceAIDeviceAcceptanceTests",
            dependencies: [
                .product(name: "OnDeviceAIApple", package: "OnDeviceAIApple"),
                .product(name: "OnDeviceAILiteRT", package: "OnDeviceAIApple"),
            ],
            resources: [.copy("build/Assets")]
        ),
    ],
    // Kotlin Objective-C callbacks use explicit locks at the native boundary.
    swiftLanguageModes: [.v5]
)
