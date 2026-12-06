import CryptoKit
import Foundation
import OnDeviceAI
import OnDeviceAIOnnx
import XCTest

final class TrainedEmbeddingAcceptanceTests: XCTestCase {
    func testPinnedTokensAndPaddedNativeVectorsMatchIndependentReference() throws {
        let fixture = try Fixture.load()
        let tokenizer = try fixture.tokenizer()
        // Establish preprocessing equality before initializing either native session.
        for sample in fixture.reference.cases {
            let ids = tokenizer.encode(text: sample.text, maxTokens: 256)
            XCTAssertEqual((0..<ids.size).map { ids.get(index: $0) }, sample.inputIds, sample.id)
        }
        var unpadded: [String: [Double]] = [:]
        for padded in [false, true] {
            let backend = OnnxNativeBackend()
            defer { XCTAssertNil(unload(backend)) }
            try load(backend, model: fixture.model(padded: padded))
            for sample in fixture.reference.cases {
                let vector = try embed(backend, sample: sample, padded: padded)
                try compare(vector, sample.embedding, identifier: sample.id)
                if padded {
                    try compare(vector, XCTUnwrap(unpadded[sample.id]), identifier: sample.id)
                } else {
                    unpadded[sample.id] = vector
                }
            }
            XCTAssertNil(unload(backend))
            XCTAssertNil(unload(backend))
            try load(backend, model: fixture.model(padded: padded))
            let first = try XCTUnwrap(fixture.reference.cases.first)
            try compare(embed(backend, sample: first, padded: padded), first.embedding, identifier: first.id)
        }
    }

    func testSyntheticRetrievalTargetsMatchNativeEmbeddings() throws {
        let fixture = try Fixture.load()
        let backend = OnnxNativeBackend()
        defer { XCTAssertNil(unload(backend)) }
        try load(backend, model: fixture.model(padded: false))
        let documents = fixture.reference.cases.filter { $0.role == "document" }
        var vectors: [String: [Double]] = [:]
        for document in documents {
            vectors[document.id] = try embed(backend, sample: document, padded: false)
        }
        let queries = fixture.reference.cases.filter { $0.role == "query" }
        XCTAssertEqual(4, queries.count)
        for query in queries {
            let vector = try embed(backend, sample: query, padded: false)
            var ranked: [(id: String, score: Double)] = []
            for document in documents {
                let candidate = try XCTUnwrap(vectors[document.id])
                ranked.append((document.id, cosine(vector, candidate)))
            }
            ranked.sort { left, right in
                if left.score == right.score { return left.id < right.id }
                return left.score > right.score
            }
            XCTAssertEqual(query.expectedDocumentId, ranked.first?.id, query.id)
        }
    }

    private func load(_ backend: OnnxNativeBackend, model: OnnxEmbeddingModel) throws {
        let done = expectation(description: "model load")
        var failure: FailureReason?
        _ = backend.load(model: model, completion: Completion { reason in failure = reason; done.fulfill() })
        wait(for: [done], timeout: 30)
        try require(failure == nil, "Native model initialization failed")
    }

    private func unload(_ backend: OnnxNativeBackend) -> FailureReason? {
        let done = expectation(description: "model unload")
        var failure: FailureReason?
        _ = backend.unload(completion: Completion { reason in failure = reason; done.fulfill() })
        wait(for: [done], timeout: 30)
        return failure
    }

    private func embed(_ backend: OnnxNativeBackend, sample: Sample, padded: Bool) throws -> [Double] {
        let active = sample.inputIds.count
        let sequence = padded ? 256 : active
        let ids = sample.inputIds + [Int64](repeating: 0, count: sequence - active)
        let mask = [Int64](repeating: 1, count: active) + [Int64](repeating: 0, count: sequence - active)
        let input = OnnxTokenInput(ids: longs(ids), mask: longs(mask), types: longs([Int64](repeating: 0, count: sequence)))
        let done = expectation(description: "native tensor " + sample.id)
        var output: [Float]?
        var outputSequence: Int32 = 0
        var dimensions: Int32 = 0
        var failure: FailureReason?
        _ = backend.embed(input: input, callback: Output { values, length, width, reason in
            output = values; outputSequence = length; dimensions = width; failure = reason
            done.fulfill()
        })
        wait(for: [done], timeout: 30)
        try require(failure == nil, "Native embedding failed: " + sample.id)
        let values = try XCTUnwrap(output, "Missing native tensor: " + sample.id)
        try require(outputSequence == Int32(sequence) && dimensions == 384 && values.count == sequence * 384,
                    "Native tensor shape mismatch: " + sample.id)
        try require(values.allSatisfy { $0.isFinite }, "Nonfinite native tensor: " + sample.id)
        // Independent Swift mean/L2 oracle: active CLS/SEP rows participate;
        // trailing padded rows are excluded before the Double mean is normalized.
        var mean = [Double](repeating: 0, count: 384)
        for token in 0..<active {
            for dimension in 0..<384 { mean[dimension] += Double(values[token * 384 + dimension]) }
        }
        mean = mean.map { $0 / Double(active) }
        let norm = sqrt(mean.reduce(0) { $0 + $1 * $1 })
        try require(norm.isFinite && norm > 0, "Invalid native pooled vector: " + sample.id)
        return mean.map { $0 / norm }
    }

    private func compare(_ actual: [Double], _ expected: [Double], identifier: String) throws {
        try require(actual.count == 384 && expected.count == 384, "Vector dimension mismatch: " + identifier)
        try require(actual.allSatisfy { $0.isFinite } && expected.allSatisfy { $0.isFinite }, "Nonfinite vector: " + identifier)
        XCTAssertEqual(1, sqrt(actual.reduce(0) { $0 + $1 * $1 }), accuracy: 1e-5, identifier)
        XCTAssertEqual(1, sqrt(expected.reduce(0) { $0 + $1 * $1 }), accuracy: 1e-5, identifier)
        XCTAssertLessThanOrEqual(zip(actual, expected).map { abs($0 - $1) }.max() ?? .infinity, 1e-4, identifier)
        XCTAssertGreaterThanOrEqual(cosine(actual, expected), 0.99999, identifier)
    }
}

private struct Fixture {
    let assets: URL
    let reference: Reference

    static func load() throws -> Fixture {
        let assets = try XCTUnwrap(Bundle.module.resourceURL).appendingPathComponent("Assets", isDirectory: true)
        let decoder = JSONDecoder()
        let lock = try decoder.decode(AssetLock.self, from: Data(contentsOf: assets.appendingPathComponent("assets.lock.json")))
        let expectedPaths: Set<String> = ["README.md", "config.json", "sentence_bert_config.json", "1_Pooling/config.json",
                                          "tokenizer_config.json", "special_tokens_map.json", "vocab.txt", "tokenizer.json", "onnx/model.onnx"]
        try require(lock.schemaVersion == 1 && lock.repository == "sentence-transformers/all-MiniLM-L6-v2" &&
                    lock.revision == "1110a243fdf4706b3f48f1d95db1a4f5529b4d41" && lock.license == "Apache-2.0", "Unexpected asset provenance")
        try require(lock.files.count == expectedPaths.count && Set(lock.files.map { $0.path }) == expectedPaths, "Unexpected asset inventory")
        for entry in lock.files {
            try require(entry.sizeBytes > 0 && entry.sizeBytes <= 100 * 1024 * 1024, "Asset size exceeds validation envelope")
            let result = try fingerprint(assets.appendingPathComponent(entry.path), maximum: entry.sizeBytes)
            try require(result.bytes == entry.sizeBytes && result.digest == entry.sha256, "Pinned asset mismatch: " + entry.path)
        }
        let reference = try decoder.decode(Reference.self, from: Data(contentsOf: assets.appendingPathComponent("reference.json")))
        try require(reference.schemaVersion == 1 && reference.model.repository == lock.repository &&
                    reference.model.revision == lock.revision && reference.model.dimensions == 384 && reference.model.maxSequenceTokens == 256,
                    "Unexpected reference model profile")
        try require(reference.model.graphSha256 == lock.files.first { $0.path == "onnx/model.onnx" }?.sha256 &&
                    reference.model.vocabularySha256 == lock.files.first { $0.path == "vocab.txt" }?.sha256, "Reference artifact identity mismatch")
        let profile = reference.reference
        try require(profile.onnxRuntime == "1.24.3" && profile.tokenizers == "0.23.3" && profile.numpy == "2.2.6" &&
                    profile.pooling == "masked-mean-double-l2-v1" && profile.executionProvider == "CPUExecutionProvider" &&
                    profile.intraOpThreads == 1 && profile.interOpThreads == 1, "Unexpected reference execution profile")
        let corpusURL = assets.appendingPathComponent("corpus.json")
        try require(fingerprint(corpusURL, maximum: 65536).digest == reference.corpusSha256, "Reference corpus identity mismatch")
        let corpus = try decoder.decode(Corpus.self, from: Data(contentsOf: corpusURL))
        try require(corpus.schemaVersion == 1 && corpus.cases.count == 14 && reference.cases.count == corpus.cases.count, "Unexpected reference corpus")
        try require(Set(reference.cases.map { $0.id }).count == reference.cases.count, "Duplicate fixture identifiers")
        for (source, sample) in zip(corpus.cases, reference.cases) {
            try require(source.id == sample.id && source.text == sample.text && source.role == sample.role &&
                        source.expectedDocumentId == sample.expectedDocumentId, "Corpus/reference mismatch")
            try require(["document", "query", "probe"].contains(sample.role), "Unsupported fixture role")
            try require(!sample.text.isEmpty && sample.text.utf16.count <= 8192 && sample.text.unicodeScalars.allSatisfy {
                $0.value == 9 || $0.value == 10 || $0.value == 13 || (32...126).contains($0.value)
            }, "Fixture exceeds ASCII profile")
            try require(!["[PAD]", "[UNK]", "[CLS]", "[SEP]", "[MASK]"].contains { sample.text.contains($0) }, "AddedTokens exceed fixture profile")
            try require((2...256).contains(sample.inputIds.count) && sample.inputIds.first == 101 && sample.inputIds.last == 102 &&
                        sample.inputIds.allSatisfy { (Int64(0)..<Int64(30522)).contains($0) }, "Fixture token sequence exceeds model profile")
            try require(sample.embedding.count == 384 && sample.embedding.allSatisfy { $0.isFinite }, "Invalid reference vector")
        }
        let documents = Set(reference.cases.filter { $0.role == "document" }.map { $0.id })
        let queries = reference.cases.filter { $0.role == "query" }
        try require(documents.count == 4 && queries.count == 4 && queries.allSatisfy {
            guard let target = $0.expectedDocumentId else { return false }
            return documents.contains(target)
        }, "Unexpected synthetic retrieval targets")
        return Fixture(assets: assets, reference: reference)
    }

    func tokenizer() throws -> BertWordPieceTokenizer {
        let data = try Data(contentsOf: assets.appendingPathComponent("vocab.txt"))
        let text = try XCTUnwrap(String(data: data, encoding: .utf8), "Vocabulary must be UTF-8")
        var lines = text.components(separatedBy: "\n")
        if lines.last == "" { lines.removeLast() }
        try require(lines.count == 30522 && Set(lines.map { Data($0.utf8) }).count == lines.count, "Unexpected vocabulary inventory")
        try require(lines[0] == "[PAD]" && lines[100] == "[UNK]" && lines[101] == "[CLS]" && lines[102] == "[SEP]",
                    "Unexpected vocabulary special-token positions")
        try require(lines.reduce(0) { $0 + $1.utf16.count } <= 4 * 1024 * 1024, "Vocabulary exceeds shared aggregate bound")
        try require(lines.allSatisfy { !$0.isEmpty && $0.utf16.count <= 256 && $0.unicodeScalars.allSatisfy {
            $0.value >= 32 && !(127...159).contains($0.value)
        } }, "Vocabulary exceeds the shared constructor profile")
        return BertWordPieceTokenizer(vocabulary: WordPieceVocabulary(lines: lines), lowerCase: true, maxWordCharacters: 100)
    }

    func model(padded: Bool) -> OnnxEmbeddingModel {
        OnnxEmbeddingModel(path: assets.appendingPathComponent("onnx/model.onnx").path,
            id: "all-MiniLM-L6-v2", revision: reference.model.graphSha256, dimensions: 384, vocabularySize: 30522,
            estimatedResidentBytes: 256 * 1024 * 1024, maxSequenceTokens: 256, padToMaximum: padded,
            maxInputCodePoints: 8192, documentPrefix: "", queryPrefix: "", inputIdsName: "input_ids",
            attentionMaskName: "attention_mask", tokenTypeIdsName: "token_type_ids", outputName: "last_hidden_state", intraOpThreads: 1)
    }
}

private struct Reference: Decodable {
    let schemaVersion: Int
    let model: ModelProfile
    let reference: ReferenceProfile
    let corpusSha256: String
    let cases: [Sample]
}
private struct ModelProfile: Decodable {
    let repository, revision, graphSha256, vocabularySha256: String
    let dimensions, maxSequenceTokens: Int
}
private struct ReferenceProfile: Decodable {
    let onnxRuntime, tokenizers, numpy, pooling, executionProvider: String
    let intraOpThreads, interOpThreads: Int
}
private struct Sample: Decodable {
    let id, text, role: String
    let inputIds: [Int64]
    let embedding: [Double]
    let expectedDocumentId: String?
}
private struct Corpus: Decodable { let schemaVersion: Int; let cases: [SourceCase] }
private struct SourceCase: Decodable { let id, text, role: String; let expectedDocumentId: String? }
private struct AssetLock: Decodable {
    let schemaVersion: Int
    let repository, revision, license: String
    let files: [AssetEntry]
}
private struct AssetEntry: Decodable { let path: String; let sizeBytes: Int; let sha256: String }
private struct FixtureFailure: Error { let reason: String }

private func require(_ condition: Bool, _ reason: String) throws {
    if !condition { throw FixtureFailure(reason: reason) }
}
private func fingerprint(_ path: URL, maximum: Int) throws -> (bytes: Int, digest: String) {
    let source = try FileHandle(forReadingFrom: path)
    defer { try? source.close() }
    var hash = SHA256()
    var bytes = 0
    while let chunk = try source.read(upToCount: 64 * 1024), !chunk.isEmpty {
        bytes += chunk.count
        try require(bytes <= maximum, "Asset exceeds its pinned size")
        hash.update(data: chunk)
    }
    return (bytes, hash.finalize().map { String(format: "%02x", $0) }.joined())
}
private func longs(_ values: [Int64]) -> KotlinLongArray {
    let result = KotlinLongArray(size: Int32(values.count))
    for (index, value) in values.enumerated() { result.set(index: Int32(index), value: value) }
    return result
}
private func cosine(_ left: [Double], _ right: [Double]) -> Double {
    let numerator = zip(left, right).reduce(0) { $0 + $1.0 * $1.1 }
    return numerator / sqrt(left.reduce(0) { $0 + $1 * $1 } * right.reduce(0) { $0 + $1 * $1 })
}
private final class Completion: NSObject, OnnxCompletionCallback {
    let body: (FailureReason?) -> Void
    init(_ body: @escaping (FailureReason?) -> Void) { self.body = body }
    func onSuccess() { body(nil) }
    func onFailure(reason: FailureReason) { body(reason) }
}
private final class Output: NSObject, OnnxEmbeddingCallback {
    let body: ([Float]?, Int32, Int32, FailureReason?) -> Void
    init(_ body: @escaping ([Float]?, Int32, Int32, FailureReason?) -> Void) { self.body = body }
    func onOutput(values: KotlinFloatArray, sequenceLength: Int32, dimensions: Int32) {
        guard values.size > 0 && values.size <= 256 * 384 else { body(nil, 0, 0, .protocolViolation); return }
        body((0..<values.size).map { values.get(index: $0) }, sequenceLength, dimensions, nil)
    }
    func onFailure(reason: FailureReason) { body(nil, 0, 0, reason) }
}
