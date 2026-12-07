import CryptoKit
import Foundation
import OnDeviceAI
import OnDeviceAILiteRT
import XCTest

/// Real LiteRT-LM CPU execution with the checksum-pinned 135M model; no FakeRuntime.
final class LiteRTDeviceAcceptanceTests: XCTestCase {
    func testRealWeightLoadCountGenerationUnloadAndReload() async throws {
        try await acceptanceCase("IOS-LITERT-01") {
            let model = try self.verifiedModel()
            let backend = LiteRTNativeBackend()
            do {
                try await self.load(backend, model: model)
                let counted = self.expectation(description: "real rendered token count")
                let count = TokenProbe(counted)
                let counting = backend.countTokens(prompt: acceptancePrompt, callback: count)
                await self.fulfillment(of: [counted], timeout: 30)
                let tokens = count.state.read()
                guard tokens.received else { counting.cancel(); throw AcceptanceIssue.callbackTimeout }
                try requireAcceptance(tokens.failure == nil && tokens.tokens > 0 &&
                                      tokens.tokens < model.contextWindowTokens, .tokenCountingFailure)
                let first = try await self.generate(backend)
                try validateCompletedStream(first)
                try await self.unload(backend)
                try await self.unload(backend)
                try await self.load(backend, model: model)
                let second = try await self.generate(backend)
                try validateCompletedStream(second)
                try await self.unload(backend)
                return ["assetHashVerified": true, "modelBytes": 142_819_328,
                        "loadedAndReloaded": true, "completedGenerations": 2,
                        "countIsEstimated": !tokens.exact,
                        "inputTokenCount": Int(tokens.tokens),
                        "firstOutputCharacters": first.text.utf16.count,
                        "secondOutputCharacters": second.text.utf16.count,
                        "idempotentUnload": true]
            } catch {
                try? await self.unload(backend)
                throw error
            }
        }
    }

    func testRealWeightNativeGuidanceProducesCompleteBooleanObject() async throws {
        try await acceptanceCase("IOS-LITERT-02") {
            let model = try self.verifiedModel()
            let backend = LiteRTNativeBackend()
            do {
                try await self.load(backend, model: model)
                let observed = try await self.generate(backend, structured: true)
                try validateCompletedStream(observed)
                try validateBooleanObject(observed.text)
                try await self.unload(backend)
                return ["assetHashVerified": true, "nativeConstraintRequested": true,
                        "completeObjectValidated": true, "outputCharacters": observed.text.utf16.count]
            } catch {
                try? await self.unload(backend)
                throw error
            }
        }
    }

    func testRealWeightActiveCancellationDrainsBeforeUnloadAndReuse() async throws {
        try await acceptanceCase("IOS-LITERT-03") {
            let model = try self.verifiedModel()
            let backend = LiteRTNativeBackend()
            let slot = CancellationSlot()
            defer { slot.cancel(); slot.clear() }
            do {
                try await self.load(backend, model: model)
                let visible = self.expectation(description: "real token before cancellation")
                let done = self.expectation(description: "native cancellation and drain terminal")
                let probe = StreamProbe(terminal: done, firstVisible: { slot.cancel(); visible.fulfill() })
                let operation = backend.stream(
                    prompt: "Explain photosynthesis in five numbered steps.", maxOutputTokens: 64, callback: probe
                )
                slot.install { operation.cancel() }
                await self.fulfillment(of: [visible, done], timeout: 90)
                let observed = probe.state.read()
                try requireAcceptance(observed.updates > 0, .cancellationNotObserved)
                try requireAcceptance(observed.terminalCallbacks == 1 && !observed.completed &&
                                      observed.failure == .unavailable, .cancellationNotObserved)
                try await Task.sleep(nanoseconds: 100_000_000)
                let settled = probe.state.read()
                try requireAcceptance(settled.updates == observed.updates && settled.terminalCallbacks == 1 &&
                                      settled.lateCallbacks == 0, .duplicateOrLateCallback)
                // The LiteRT bridge emits its terminal callback only after wait/delete cleanup.
                let next = try await self.generate(backend)
                try validateCompletedStream(next)
                try await self.unload(backend)
                return ["assetHashVerified": true, "cancelledAfterVisibleOutput": true,
                        "nativeTerminalAfterDrain": true, "subsequentRequestCompleted": true,
                        "unloadCompleted": true]
            } catch {
                try? await self.unload(backend)
                throw error
            }
        }
    }

    func testRealLoadedEngineRejectsInvalidOutputLimitAndStillGenerates() async throws {
        try await acceptanceCase("IOS-LITERT-04") {
            let backend = LiteRTNativeBackend()
            do {
                try await self.load(backend, model: self.verifiedModel())
                let done = self.expectation(description: "invalid reserve rejected")
                let probe = StreamProbe(terminal: done)
                let operation = backend.stream(prompt: acceptancePrompt, maxOutputTokens: 0, callback: probe)
                await self.fulfillment(of: [done], timeout: 15)
                let observed = probe.state.read()
                guard observed.terminalCallbacks > 0 else { operation.cancel(); throw AcceptanceIssue.callbackTimeout }
                try requireAcceptance(observed.failure == .invalidRequest && !observed.completed &&
                                      observed.updates == 0 && observed.terminalCallbacks == 1, .outputBoundExceeded)
                let next = try await self.generate(backend)
                try validateCompletedStream(next)
                try await self.unload(backend)
                return ["invalidReserveRejected": true, "visibleUpdatesBeforeRejection": observed.updates,
                        "subsequentRequestCompleted": true]
            } catch {
                try? await self.unload(backend)
                throw error
            }
        }
    }

    private func load(_ backend: LiteRTNativeBackend, model: LiteRtModel) async throws {
        let done = expectation(description: "real CPU engine initialization")
        let probe = CompletionProbe(done)
        let operation = backend.load(model: model, callback: probe)
        await fulfillment(of: [done], timeout: 90)
        let observed = probe.state.read()
        guard observed.received else { operation.cancel(); throw AcceptanceIssue.callbackTimeout }
        try requireAcceptance(observed.succeeded, .loadFailure)
    }

    private func unload(_ backend: LiteRTNativeBackend) async throws {
        let done = expectation(description: "real CPU engine disposal")
        let probe = CompletionProbe(done)
        let operation = backend.unload(callback: probe)
        await fulfillment(of: [done], timeout: 60)
        let observed = probe.state.read()
        guard observed.received else { operation.cancel(); throw AcceptanceIssue.callbackTimeout }
        try requireAcceptance(observed.succeeded, .unloadFailure)
    }

    private func generate(_ backend: LiteRTNativeBackend, structured: Bool = false) async throws -> StreamObservation {
        let done = expectation(description: "real CPU generation terminal")
        let probe = StreamProbe(terminal: done)
        let operation: LiteRtOperation
        if structured {
            operation = backend.streamStructured(
                prompt: acceptanceStructuredPrompt, schemaJson: acceptanceSchema,
                maxOutputTokens: 64, callback: probe
            )
        } else {
            operation = backend.stream(prompt: acceptancePrompt, maxOutputTokens: 64, callback: probe)
        }
        await fulfillment(of: [done], timeout: 90)
        let observed = probe.state.read()
        guard observed.terminalCallbacks > 0 else { operation.cancel(); throw AcceptanceIssue.callbackTimeout }
        try await Task.sleep(nanoseconds: 100_000_000)
        return probe.state.read()
    }

    private func verifiedModel() throws -> LiteRtModel {
        do {
            guard let resources = Bundle.module.resourceURL else { throw AcceptanceIssue.assetMissingOrInvalid }
            let assets = resources.appendingPathComponent("Assets", isDirectory: true)
            let data = try Data(contentsOf: assets.appendingPathComponent("model-catalog.json"))
            let catalog = try JSONDecoder().decode(ModelCatalog.self, from: data)
            try requireAcceptance(catalog.formatVersion == 1 && catalog.text.asset == "text/model.litertlm" &&
                                  catalog.text.contextTokens == 2_048 && catalog.text.maxOutputTokens == 128 &&
                                  catalog.text.residentBytes == 536_870_912 && catalog.text.runtimeVersion == "0.20.0" &&
                                  catalog.text.license == "Apache-2.0", .assetMissingOrInvalid)
            let graph = catalog.assets.filter { $0.entry == "text/model.litertlm" }
            let cards = catalog.assets.filter { $0.entry == "text/MODEL_CARD.md" }
            try requireAcceptance(graph.count == 1 && cards.count == 1, .assetMissingOrInvalid)
            try requireAcceptance(graph[0].sizeBytes == 142_819_328 &&
                                  graph[0].sha256 == "ccdc5c85735743f081b7d44ca309cab569f76c0f2f0e8e163449a63721969c37" &&
                                  graph[0].repository == "litert-community/SmolLM2-135M-Instruct" &&
                                  graph[0].revision == "f7e76881373410af03873a1d92e939495ba98f7b" &&
                                  cards[0].sizeBytes == 1_095 &&
                                  cards[0].sha256 == "d6ea9850215b2af2856c65050c5bb37dba69d98f21f4a64e6e66c1586345d35c",
                                  .assetMissingOrInvalid)
            for entry in [graph[0], cards[0]] {
                let url = assets.appendingPathComponent(entry.entry)
                let digest = try fingerprint(url, maximum: entry.sizeBytes)
                try requireAcceptance(digest.bytes == entry.sizeBytes && digest.hash == entry.sha256, .assetMissingOrInvalid)
            }
            return LiteRtModel(path: assets.appendingPathComponent(graph[0].entry).path,
                               contextWindowTokens: 2_048, maxOutputTokens: 64, estimatedResidentBytes: 536_870_912)
        } catch {
            throw AcceptanceIssue.assetMissingOrInvalid
        }
    }
}

private struct ModelCatalog: Decodable {
    let formatVersion: Int
    let assets: [ModelAsset]
    let text: TextProfile
}
private struct ModelAsset: Decodable {
    let entry, sha256, repository, revision: String
    let sizeBytes: Int
}
private struct TextProfile: Decodable {
    let asset, runtimeVersion, license: String
    let contextTokens, maxOutputTokens: Int
    let residentBytes: Int64
}

private func fingerprint(_ path: URL, maximum: Int) throws -> (bytes: Int, hash: String) {
    let file = try FileHandle(forReadingFrom: path)
    defer { try? file.close() }
    var hasher = SHA256()
    var total = 0
    while let bytes = try file.read(upToCount: 64 * 1_024), !bytes.isEmpty {
        total += bytes.count
        try requireAcceptance(total <= maximum, .assetMissingOrInvalid)
        hasher.update(data: bytes)
    }
    return (total, hasher.finalize().map { String(format: "%02x", $0) }.joined())
}
