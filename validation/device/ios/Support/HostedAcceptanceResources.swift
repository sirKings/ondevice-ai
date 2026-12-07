import Foundation

/// The same acceptance sources use SwiftPM's Bundle.module in package runs.
/// In this hosted target the blue Assets folder is copied into the XCTest bundle.
private final class HostedAcceptanceBundleMarker: NSObject {}

extension Bundle {
    static var module: Bundle { Bundle(for: HostedAcceptanceBundleMarker.self) }
}
