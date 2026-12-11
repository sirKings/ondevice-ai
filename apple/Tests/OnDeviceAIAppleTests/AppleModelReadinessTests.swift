import Foundation
#if canImport(OnDeviceAIAppleBridge)
@testable import OnDeviceAIAppleBridge
#else
import OnDeviceAIConstraints
#endif
import XCTest

/// The exact same source is hash-bound into the independent C-bridge test package.
/// All models, preparation leases and clocks below are authored; no OS model is loaded.
final class AppleModelReadinessTests: XCTestCase {
    func testUnavailableReasonsNeverReadCapacityOrPrepare() async throws {
        for state: ReadinessState in [.notReady, .notEnabled, .unsupportedDevice] {
            let model = ReadinessFixture()
            model.availability = { _ in state }
            let result = try await model.resolve()
            XCTAssertEqual(result, .unavailable(state))
            XCTAssertEqual(model.reads, 0)
            XCTAssertEqual(model.preparations, 0)
            XCTAssertTrue(model.delays.isEmpty)
        }
    }

    func testPositiveCapacityUsesActualValueWithoutPreparing() async throws {
        for value in [1, 4_096, 8_192, Int(Int32.max)] {
            let model = ReadinessFixture()
            model.capacity = { _ in value }
            let result = try await model.resolve()
            XCTAssertEqual(result, .ready(Int32(value)))
            XCTAssertEqual(model.reads, 1)
            XCTAssertEqual(model.preparations, 0)
            XCTAssertTrue(model.delays.isEmpty)
        }
    }

    func testUninitializedMetadataPreparesOnceAndPreservesActualCapacity() async throws {
        for initial in [0, -1] {
            let model = ReadinessFixture()
            model.capacity = { probe in probe == 1 ? initial : 8_192 }
            let result = try await model.resolve()
            XCTAssertEqual(result, .ready(8_192))
            XCTAssertEqual(model.preparations, 1)
            XCTAssertEqual(model.reads, 2)
        }
    }

    func testRetainedSessionSurvivesEveryReadAndPauseThenReleasesOnSuccess() async throws {
        let model = ReadinessFixture()
        weak var lease: ReadinessLease?
        var released = 0
        model.prepare = {
            let created = ReadinessLease { released += 1 }
            lease = created
            return created
        }
        model.capacity = { probe in
            if probe > 1 { XCTAssertNotNil(lease) }
            return probe < 4 ? 0 : 12_288
        }
        model.pause = { [unowned model] seconds in
            XCTAssertNotNil(lease)
            model.time += seconds
        }
        let result = try await model.resolve()
        XCTAssertEqual(result, .ready(12_288))
        XCTAssertEqual(model.preparations, 1)
        XCTAssertEqual(model.delays, [0.5, 0.5])
        XCTAssertNil(lease)
        XCTAssertEqual(released, 1)
    }

    func testPersistentZeroCapacityStopsAtDeadlineWithoutInventingBudget() async throws {
        let model = ReadinessFixture()
        var released = 0
        model.prepare = { ReadinessLease { released += 1 } }
        let result = try await model.resolve()
        XCTAssertEqual(result, .notReady)
        XCTAssertEqual(model.time, 30)
        XCTAssertEqual(model.preparations, 1)
        XCTAssertTrue(model.readTimes.allSatisfy { $0 < 30 })
        XCTAssertTrue(model.delays.allSatisfy { $0 > 0 && $0 <= 0.5 })
        XCTAssertEqual(released, 1)
    }

    func testNativeReadThatExceedsDeadlineCannotPublishLateCapacity() async throws {
        let model = ReadinessFixture()
        model.capacity = { [unowned model] _ in
            model.time = 31
            return 8_192
        }
        let result = try await model.resolve()
        XCTAssertEqual(result, .notReady)
        XCTAssertEqual(model.reads, 1)
        XCTAssertEqual(model.preparations, 0)
    }

    func testAvailabilityChangeBeforePreparationPreservesReason() async throws {
        let model = ReadinessFixture()
        var state = ReadinessState.available
        model.availability = { _ in state }
        model.capacity = { _ in state = .unsupportedDevice; return 0 }
        let result = try await model.resolve()
        XCTAssertEqual(result, .unavailable(.unsupportedDevice))
        XCTAssertEqual(model.reads, 1)
        XCTAssertEqual(model.preparations, 0)
    }

    func testAvailabilityChangeAfterPreparationStopsReadsAndReleasesSession() async throws {
        let model = ReadinessFixture()
        var state = ReadinessState.available
        var released = 0
        model.availability = { _ in state }
        model.prepare = {
            state = .notEnabled
            return ReadinessLease { released += 1 }
        }
        let result = try await model.resolve()
        XCTAssertEqual(result, .unavailable(.notEnabled))
        XCTAssertEqual(model.reads, 1)
        XCTAssertEqual(model.preparations, 1)
        XCTAssertEqual(released, 1)
    }

    func testOverflowBeforeOrAfterPreparationFailsClosedAndReleasesSession() async {
        for initialZero in [false, true] {
            let model = ReadinessFixture()
            var released = 0
            model.capacity = { probe in initialZero && probe == 1 ? 0 : Int(Int32.max) + 1 }
            model.prepare = { ReadinessLease { released += 1 } }
            do {
                _ = try await model.resolve()
                XCTFail("Overflow must fail closed")
            } catch AppleModelCapacityError.invalidCapacity {
                XCTAssertEqual(model.preparations, initialZero ? 1 : 0)
                XCTAssertEqual(released, initialZero ? 1 : 0)
            } catch {
                XCTFail("Unexpected error category")
            }
        }
    }

    func testPreparationFailurePropagatesWithoutAnotherRead() async {
        let model = ReadinessFixture()
        model.prepare = { throw ReadinessTestFailure.preparation }
        do {
            _ = try await model.resolve()
            XCTFail("Preparation failure must propagate")
        } catch ReadinessTestFailure.preparation {
            XCTAssertEqual(model.reads, 1)
            XCTAssertEqual(model.preparations, 1)
            XCTAssertTrue(model.delays.isEmpty)
        } catch {
            XCTFail("Unexpected error category")
        }
    }

    func testSleepFailurePropagatesAndReleasesSession() async {
        let model = ReadinessFixture()
        var released = 0
        model.prepare = { ReadinessLease { released += 1 } }
        model.pause = { _ in throw ReadinessTestFailure.sleep }
        do {
            _ = try await model.resolve()
            XCTFail("Sleep failure must propagate")
        } catch ReadinessTestFailure.sleep {
            XCTAssertEqual(model.reads, 2)
            XCTAssertEqual(model.preparations, 1)
            XCTAssertEqual(released, 1)
        } catch {
            XCTFail("Unexpected error category")
        }
    }

    func testCancellationBeforeEntryDoesNotProbeOrPrepare() async {
        let model = ReadinessFixture()
        let gate = ReadinessGate()
        let task = Task {
            await gate.wait()
            return try await model.resolve()
        }
        task.cancel()
        await gate.open()
        await assertCancelled(task)
        XCTAssertEqual(model.availabilityReads, 0)
        XCTAssertEqual(model.reads, 0)
        XCTAssertEqual(model.preparations, 0)
    }

    func testCancellationDuringPreparationDoesNotResumeMetadataReads() async {
        let model = ReadinessFixture()
        let entered = expectation(description: "authored preparation suspended")
        var released = 0
        model.prepare = {
            let lease = ReadinessLease { released += 1 }
            defer { withExtendedLifetime(lease) {} }
            entered.fulfill()
            try await Task.sleep(nanoseconds: UInt64.max)
            return lease
        }
        let task = Task { try await model.resolve() }
        await fulfillment(of: [entered], timeout: 2)
        task.cancel()
        await assertCancelled(task)
        XCTAssertEqual(model.reads, 1)
        XCTAssertEqual(model.preparations, 1)
        XCTAssertTrue(model.delays.isEmpty)
        XCTAssertEqual(released, 1)
    }

    func testCancellationDuringPauseReleasesRetainedSessionWithoutMoreReads() async {
        let model = ReadinessFixture()
        let entered = expectation(description: "authored pause suspended")
        weak var lease: ReadinessLease?
        var released = 0
        model.prepare = {
            let created = ReadinessLease { released += 1 }
            lease = created
            return created
        }
        model.pause = { _ in
            XCTAssertNotNil(lease)
            entered.fulfill()
            try await Task.sleep(nanoseconds: UInt64.max)
        }
        let task = Task { try await model.resolve() }
        await fulfillment(of: [entered], timeout: 2)
        task.cancel()
        await assertCancelled(task)
        XCTAssertEqual(model.reads, 2)
        XCTAssertEqual(model.preparations, 1)
        XCTAssertNil(lease)
        XCTAssertEqual(released, 1)
    }

    private func assertCancelled(_ task: Task<AppleModelCapacityResult<ReadinessState>, Error>) async {
        do {
            _ = try await task.value
            XCTFail("Cancellation must propagate")
        } catch is CancellationError {
        } catch {
            XCTFail("Unexpected error category")
        }
    }
}

private enum ReadinessState: Equatable {
    case available, notReady, notEnabled, unsupportedDevice
}

private enum ReadinessTestFailure: Error {
    case preparation, sleep
}

private final class ReadinessLease {
    let released: () -> Void
    init(_ released: @escaping () -> Void = {}) { self.released = released }
    deinit { released() }
}

private final class ReadinessFixture {
    var availability: (Int) -> ReadinessState = { _ in .available }
    var capacity: (Int) -> Int = { _ in 0 }
    var prepare: () async throws -> AnyObject = { ReadinessLease() }
    var pause: ((TimeInterval) async throws -> Void)?
    var time: TimeInterval = 0
    var availabilityReads = 0
    var reads = 0
    var preparations = 0
    var delays: [TimeInterval] = []
    var readTimes: [TimeInterval] = []

    func resolve() async throws -> AppleModelCapacityResult<ReadinessState> {
        try await prepareAppleModelCapacity(
            available: ReadinessState.available,
            availability: {
                self.availabilityReads += 1
                return self.availability(self.availabilityReads)
            },
            contextSize: {
                self.reads += 1
                self.readTimes.append(self.time)
                return self.capacity(self.reads)
            },
            prepare: {
                self.preparations += 1
                return try await self.prepare()
            },
            now: { self.time },
            sleep: { seconds in
                self.delays.append(seconds)
                if let pause = self.pause { try await pause(seconds) }
                else { self.time += seconds }
            }
        )
    }
}

private actor ReadinessGate {
    private var isOpen = false
    private var waiters: [CheckedContinuation<Void, Never>] = []
    func wait() async {
        if isOpen { return }
        await withCheckedContinuation { waiters.append($0) }
    }
    func open() {
        isOpen = true
        let pending = waiters
        waiters.removeAll()
        pending.forEach { $0.resume() }
    }
}
