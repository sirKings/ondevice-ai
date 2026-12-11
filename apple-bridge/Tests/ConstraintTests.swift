import Foundation
import FoundationModels
@testable import OnDeviceAIAppleBridge
import XCTest

final class FoundationConstraintsTests: XCTestCase {
    func testWireReaderPreservesCanonicalEquivalentNamesAndFoundationRejectsThemExplicitly() throws {
        let json = #"{"type":"object","properties":{"é":{"type":"string"},"e\u0301":{"type":"string"}},"required":["é"],"additionalProperties":false}"#
        let parsed = try NativeConstraintSchema(json: json)
        guard case let .object(properties) = parsed.root else { return XCTFail("Expected object") }
        XCTAssertEqual(properties.count, 2)
        XCTAssertEqual(properties.map { Array($0.name.utf8) }, [[195, 169], [101, 204, 129]])
        XCTAssertEqual(properties.map(\.required), [true, false])
        guard #available(iOS 26.0, macOS 26.0, *) else { throw XCTSkip("Runtime schemas need 26") }
        XCTAssertThrowsError(try foundationModelSchema(parsed, supportsNull: false)) {
            XCTAssertEqual(($0 as? NativeConstraintFailure)?.reason, .unsupportedShape)
        }
        let enumeration = try NativeConstraintSchema(json: #"{"type":"string","enum":["é","e\u0301"]}"#)
        guard case let .string(values) = enumeration.root, let values else { return XCTFail("Expected enum") }
        XCTAssertEqual(values.map { Array($0.utf8) }, [[195, 169], [101, 204, 129]])
        XCTAssertThrowsError(try foundationModelSchema(enumeration, supportsNull: false)) {
            XCTAssertEqual(($0 as? NativeConstraintFailure)?.reason, .unsupportedShape)
        }
    }

    func testClosedProfilePreservesPropertyOrderAndOptionalVersusNullable() throws {
        guard #available(iOS 26.4, macOS 26.4, *) else { throw XCTSkip("Runtime schema null support needs 26.4") }
        let json = #"{"type":"object","properties":{"first":{"type":"string"},"requiredNullable":{"anyOf":[{"type":"string"},{"type":"null"}]},"optionalNullable":{"anyOf":[{"type":"string"},{"type":"null"}]}},"required":["requiredNullable"],"additionalProperties":false}"#
        let parsed = try NativeConstraintSchema(json: json)
        guard case let .object(properties) = parsed.root else { return XCTFail("Expected object") }
        XCTAssertEqual(properties.map(\.name), ["first", "requiredNullable", "optionalNullable"])
        XCTAssertEqual(properties.map(\.required), [false, true, false])
        let mapped = try foundationModelSchema(parsed, supportsNull: true)
        let encoded = try JSONEncoder().encode(mapped)
        let value = try XCTUnwrap(JSONSerialization.jsonObject(with: encoded) as? [String: Any])
        XCTAssertEqual(value["required"] as? [String], ["requiredNullable"])
        XCTAssertEqual(value["additionalProperties"] as? Bool, false)
        XCTAssertEqual(value["x-order"] as? [String], ["first", "requiredNullable", "optionalNullable"])
    }

    func testPrimitiveArrayEnumAndSafeIntegerMappingUsesActualDynamicSchemas() throws {
        guard #available(iOS 26.0, macOS 26.0, *) else { throw XCTSkip("Runtime schemas need 26") }
        for json in [
            #"{"type":"array","items":{"type":"string","enum":["猫","dog"]}}"#,
            #"{"type":"boolean"}"#,
            #"{"type":"integer","minimum":-2147483648,"maximum":2147483647}"#,
            #"{"type":"number","minimum":-3.5,"maximum":3.5}"#,
        ] {
            let encoded = try JSONEncoder().encode(foundationModelSchema(NativeConstraintSchema(json: json), supportsNull: false))
            XCTAssertNotNil(try JSONSerialization.jsonObject(with: encoded) as? [String: Any])
        }
    }

    func testNullFeatureGateFailsWithoutDroppingNullAlternative() throws {
        guard #available(iOS 26.0, macOS 26.0, *) else { throw XCTSkip("Runtime schemas need 26") }
        let schema = try NativeConstraintSchema(json: #"{"anyOf":[{"type":"string"},{"type":"null"}]}"#)
        XCTAssertThrowsError(try foundationModelSchema(schema, supportsNull: false)) {
            XCTAssertEqual(($0 as? NativeConstraintFailure)?.reason, .unsupportedFeature)
        }
    }

    func testWideIntegersAndCharacterConstraintsFailClosed() {
        for (json, reason): (String, ConstraintUnsupportedReason) in [
            (#"{"type":"integer","minimum":-9223372036854775808,"maximum":9223372036854775807}"#, .unsupportedRange),
            (#"{"type":"string","minLength":1,"maxLength":1}"#, .unsupportedFeature),
            (#"{"type":"string","pattern":".*"}"#, .unsupportedFeature),
            (#"{"type":"integer"}"#, .unsupportedRange),
        ] {
            XCTAssertThrowsError(try NativeConstraintSchema(json: json)) {
                XCTAssertEqual(($0 as? NativeConstraintFailure)?.reason, reason)
            }
        }
    }

    func testSchemaReaderRejectsDuplicatesUnknownKeywordsAndExcessiveTrees() {
        for json in [
            #"{"type":"string","type":"boolean"}"#,
            #"{"type":"string","\u0074ype":"boolean"}"#,
            #"{"type":"object","properties":{},"required":[],"additionalProperties":true}"#,
            #"{"type":"object","properties":{},"required":["missing"],"additionalProperties":false}"#,
            #"{"type":"string","enum":[]}"#,
            #"{"type":"string","enum":["same","same"]}"#,
            #"{"type":"string","enum":[1]}"#,
            #"{"type":"array","items":{"$ref":"recursive"}}"#,
            #"{"type":"boolean",}"#,
            String(repeating: " ", count: 32_769),
            String(repeating: "[", count: 65) + "0" + String(repeating: "]", count: 65),
        ] { XCTAssertThrowsError(try NativeConstraintSchema(json: json)) }
    }

    func testIncompleteNativeContentCannotBecomeFinalByAutoClosingJson() throws {
        guard #available(iOS 26.0, macOS 26.0, *) else { throw XCTSkip("Generated content needs 26") }
        let partial = try GeneratedContent(json: #"{"name":"Ada"#)
        XCTAssertFalse(partial.isComplete)
        XCTAssertNoThrow(try JSONSerialization.jsonObject(with: Data(partial.jsonString.utf8)))
        XCTAssertThrowsError(try completeStructuredJSON(partial)) {
            XCTAssertEqual(($0 as? NativeFailure)?.reason, .invalidOutput)
        }
        let complete = try GeneratedContent(json: #"{"name":"Ada"}"#)
        XCTAssertTrue(complete.isComplete)
        XCTAssertEqual(try completeStructuredJSON(complete), complete.jsonString)
    }

    func testStructuredEstimateIncludesSchemaAndFramingAndStaysEstimated() throws {
        let schema = #"{"type":"string"}"#
        XCTAssertEqual(try estimatedStructuredTokens(prompt: "猫", schemaJson: schema), Int32(3 + schema.utf8.count + 64))
    }

}
