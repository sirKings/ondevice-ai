// swift-tools-version: 6.0
import Foundation
import PackageDescription

// This consumer intentionally has no source-checkout fallback. The release
// preparation command supplies an isolated package whose binary archives have
// been verified and mirrored locally before any public upload.
guard let sdkPackage = ProcessInfo.processInfo.environment["ONDEVICEAI_SWIFT_PACKAGE_PATH"],
      sdkPackage.hasPrefix("/"),
      FileManager.default.fileExists(atPath: sdkPackage + "/Package.swift") else {
    fatalError("Set ONDEVICEAI_SWIFT_PACKAGE_PATH to an absolute prepared release-package directory")
}

let package = Package(
    name: "OnDeviceAISwiftConsumer",
    platforms: [.iOS(.v17)],
    dependencies: [.package(name: "OnDeviceAIApple", path: sdkPackage)],
    targets: [
        .testTarget(
            name: "OnDeviceAISwiftConsumerTests",
            dependencies: [
                .product(name: "OnDeviceAIApple", package: "OnDeviceAIApple"),
                .product(name: "OnDeviceAILiteRT", package: "OnDeviceAIApple"),
                .product(name: "OnDeviceAIOnnx", package: "OnDeviceAIApple"),
                .product(name: "OnDeviceAINotices", package: "OnDeviceAIApple"),
            ]
        ),
    ],
    // The public Kotlin Objective-C protocols carry request-owned callbacks.
    swiftLanguageModes: [.v5]
)
