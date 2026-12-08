import Foundation
import KmpAppleHost
import OnDeviceAI
import XCTest

final class KmpAppleHostTests: XCTestCase {
    func testSharedCoreIdentityAndIdleGlobalLifecycleWithoutInference() throws {
        let host = KmpAppleHost()
        XCTAssertTrue(host.runtime.hasSameProvider(candidate: host.provider))
        XCTAssertTrue((host.runtime.provider as AnyObject) === host.provider)
        XCTAssertFalse(OnDeviceAi.shared.isInitialized)
        XCTAssertFalse(host.runtime.isGlobalInitialized)

        host.initializeGlobalWithoutInference()
        XCTAssertTrue(OnDeviceAi.shared.isInitialized)
        XCTAssertTrue(host.runtime.isGlobalInitialized)
        host.shutdownIdleGlobal()
        XCTAssertFalse(OnDeviceAi.shared.isInitialized)
        XCTAssertFalse(host.runtime.isGlobalInitialized)

        let license = host.noticeDirectoryURL.appendingPathComponent("FirstPartyLICENSE")
        XCTAssertTrue(FileManager.default.fileExists(atPath: license.path))
        XCTAssertGreaterThan(try Data(contentsOf: license).count, 0)
    }
}
