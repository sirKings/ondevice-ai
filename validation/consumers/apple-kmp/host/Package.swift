// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "KmpAppleHost",
    platforms: [.iOS(.v17)],
    products: [.library(name: "KmpAppleHost", targets: ["KmpAppleHost"])],
    dependencies: [
        // Generated from this consumer's umbrella, never the standalone SDK aggregate.
        .package(name: "OnDeviceAIApple", path: "../build/companion"),
    ],
    targets: [
        .target(
            name: "KmpAppleHost",
            dependencies: [
                .product(name: "OnDeviceAIApple", package: "OnDeviceAIApple"),
                .product(name: "OnDeviceAINotices", package: "OnDeviceAIApple"),
            ]
        ),
        .testTarget(name: "KmpAppleHostTests", dependencies: ["KmpAppleHost"]),
    ],
    swiftLanguageModes: [.v5]
)
