import Foundation
#if ONDEVICE_AI_C_BRIDGE
// ABI v1 reasons for the Kotlin-independent static bridge. The legacy Swift
// facade below continues to expose the shared Kotlin enum without conversion.
package enum ConstraintUnsupportedReason: Int32 {
    case unsupportedShape = 1, unsupportedRange = 2, unsupportedFeature = 3, unavailableBackend = 4
}
#else
import OnDeviceAI
#endif

/// The native boundary accepts only the same bounded, closed schema profile as
/// the shared IR. Keep values ordered and numbers lexical until their ranges are checked.
package indirect enum NativeConstraintNode {
    case object([NativeConstraintProperty])
    case array(NativeConstraintNode)
    case string([String]?)
    case boolean
    case integer(minimum: Int, maximum: Int)
    case number(minimum: Double, maximum: Double)
    case nullable(NativeConstraintNode)
}

package struct NativeConstraintProperty {
    package let name: String
    package let value: NativeConstraintNode
    package let required: Bool
}

package struct NativeConstraintSchema {
    package let root: NativeConstraintNode
    package let hasNullable: Bool
    package let json: String

    package init(json: String) throws {
        var parser = ConstraintJSONReader(json)
        let value = try parser.read()
        var compiler = ConstraintCompiler()
        root = try compiler.compile(value, depth: 1)
        hasNullable = compiler.hasNullable
        self.json = json
    }
}

package struct NativeConstraintFailure: Error {
    package let reason: ConstraintUnsupportedReason
    package init(_ reason: ConstraintUnsupportedReason) { self.reason = reason }
}

private indirect enum ConstraintJSON {
    case object([(String, ConstraintJSON)])
    case array([ConstraintJSON])
    case string(String)
    case number(String)
    case bool(Bool)
    case null
}

private struct ConstraintCompiler {
    var hasNullable = false
    private var properties = 0
    private var enumValues = 0
    private var nodes = 0

    mutating func compile(_ json: ConstraintJSON, depth: Int) throws -> NativeConstraintNode {
        nodes += 1
        guard depth <= 16, nodes <= 512, case let .object(entries) = json else { throw shape() }
        // Validate schema keyword spelling before making a Swift dictionary:
        // String dictionary equality treats canonically equivalent Unicode keys
        // as equal, whereas JSON property names use exact code-point identity.
        let vocabulary: Set<String> = ["type", "anyOf", "properties", "required", "additionalProperties", "items", "enum", "minimum", "maximum"]
        guard entries.allSatisfy({ vocabulary.contains($0.0) }) else { throw NativeConstraintFailure(.unsupportedFeature) }
        let object = Dictionary(uniqueKeysWithValues: entries)
        if let choices = object["anyOf"] {
            try keys(object, allowed: ["anyOf"])
            guard case let .array(values) = choices, values.count == 2 else { throw shape() }
            let nonNull = values.filter { !isNullSchema($0) }
            guard nonNull.count == 1 else { throw shape() }
            hasNullable = true
            let wrapped = try compile(nonNull[0], depth: depth + 1)
            if case .nullable = wrapped { throw shape() }
            return .nullable(wrapped)
        }
        guard case let .string(type)? = object["type"] else { throw shape() }
        switch type {
        case "object":
            try keys(object, allowed: ["type", "properties", "required", "additionalProperties"])
            guard case let .object(fields)? = object["properties"],
                  case .bool(false)? = object["additionalProperties"],
                  case let .array(rawRequired)? = object["required"] else { throw shape() }
            properties += fields.count
            guard properties <= 128 else { throw shape() }
            var required = Set<Data>()
            for field in rawRequired {
                guard case let .string(name) = field, required.insert(Data(name.utf8)).inserted else { throw shape() }
            }
            guard required.isSubset(of: Set(fields.map { Data($0.0.utf8) })) else { throw shape() }
            var result: [NativeConstraintProperty] = []
            for (name, child) in fields {
                result.append(NativeConstraintProperty(name: name, value: try compile(child, depth: depth + 1), required: required.contains(Data(name.utf8))))
            }
            return .object(result)
        case "array":
            try keys(object, allowed: ["type", "items"])
            guard let child = object["items"] else { throw shape() }
            return .array(try compile(child, depth: depth + 1))
        case "string":
            try keys(object, allowed: ["type", "enum"])
            guard let rawValues = object["enum"] else { return .string(nil) }
            guard case let .array(values) = rawValues, !values.isEmpty else { throw shape() }
            enumValues += values.count
            guard enumValues <= 256 else { throw shape() }
            var strings: [String] = []
            var unique = Set<Data>()
            for value in values {
                guard case let .string(text) = value, unique.insert(Data(text.utf8)).inserted else { throw shape() }
                strings.append(text)
            }
            return .string(strings)
        case "boolean":
            try keys(object, allowed: ["type"])
            return .boolean
        case "integer":
            try keys(object, allowed: ["type", "minimum", "maximum"])
            guard case let .number(rawMinimum)? = object["minimum"],
                  case let .number(rawMaximum)? = object["maximum"],
                  let minimum = Int(rawMinimum), let maximum = Int(rawMaximum),
                  minimum >= -9_007_199_254_740_991, maximum <= 9_007_199_254_740_991,
                  minimum <= maximum else { throw NativeConstraintFailure(.unsupportedRange) }
            return .integer(minimum: minimum, maximum: maximum)
        case "number":
            try keys(object, allowed: ["type", "minimum", "maximum"])
            guard case let .number(rawMinimum)? = object["minimum"],
                  case let .number(rawMaximum)? = object["maximum"],
                  let minimum = Double(rawMinimum), let maximum = Double(rawMaximum),
                  minimum.isFinite, maximum.isFinite, minimum <= maximum else { throw NativeConstraintFailure(.unsupportedRange) }
            return .number(minimum: minimum, maximum: maximum)
        default: throw shape()
        }
    }

    private func keys(_ object: [String: ConstraintJSON], allowed: Set<String>) throws {
        guard Set(object.keys).isSubset(of: allowed) else { throw NativeConstraintFailure(.unsupportedFeature) }
    }

    private func isNullSchema(_ value: ConstraintJSON) -> Bool {
        guard case let .object(entries) = value, entries.count == 1,
              entries[0].0 == "type", case .string("null") = entries[0].1 else { return false }
        return true
    }
}

private func shape() -> NativeConstraintFailure { NativeConstraintFailure(.unsupportedShape) }

/// A small schema-only reader prevents Foundation's duplicate-key normalization,
/// preserves declaration order, and bounds nesting before constructing containers.
private struct ConstraintJSONReader {
    let bytes: [UInt8]
    var position = 0
    var nodes = 0
    let validSize: Bool

    init(_ text: String) {
        var remaining = 32_768
        for scalar in text.unicodeScalars {
            remaining -= scalar.value > 0xFFFF ? 2 : 1
            if remaining < 0 { break }
        }
        validSize = remaining >= 0
        bytes = validSize ? Array(text.utf8) : []
    }

    mutating func read() throws -> ConstraintJSON {
        guard validSize else { throw shape() }
        let result = try value(depth: 1)
        whitespace()
        guard position == bytes.count else { throw shape() }
        return result
    }

    private mutating func value(depth: Int) throws -> ConstraintJSON {
        whitespace()
        nodes += 1
        guard depth <= 64, nodes <= 8_192, position < bytes.count else { throw shape() }
        switch bytes[position] {
        case 123:
            position += 1
            whitespace()
            var entries: [(String, ConstraintJSON)] = []
            var names = Set<Data>()
            if consume(125) { return .object(entries) }
            while true {
                let name = try string()
                guard names.insert(Data(name.utf8)).inserted else { throw shape() }
                whitespace()
                guard consume(58) else { throw shape() }
                entries.append((name, try value(depth: depth + 1)))
                whitespace()
                if consume(125) { return .object(entries) }
                guard consume(44) else { throw shape() }
                whitespace()
            }
        case 91:
            position += 1
            whitespace()
            var values: [ConstraintJSON] = []
            if consume(93) { return .array(values) }
            while true {
                values.append(try value(depth: depth + 1))
                whitespace()
                if consume(93) { return .array(values) }
                guard consume(44) else { throw shape() }
            }
        case 34: return .string(try string())
        case 116: try literal("true"); return .bool(true)
        case 102: try literal("false"); return .bool(false)
        case 110: try literal("null"); return .null
        case 45, 48...57: return .number(try number())
        default: throw shape()
        }
    }

    private mutating func string() throws -> String {
        guard consume(34) else { throw shape() }
        let start = position - 1
        var escaped = false
        while position < bytes.count {
            let byte = bytes[position]
            position += 1
            if escaped { escaped = false; continue }
            if byte == 92 { escaped = true; continue }
            if byte == 34 {
                guard let decoded = try? JSONSerialization.jsonObject(with: Data(bytes[start..<position]), options: [.fragmentsAllowed]) as? String else { throw shape() }
                return decoded
            }
            guard byte >= 32 else { throw shape() }
        }
        throw shape()
    }

    private mutating func number() throws -> String {
        let start = position
        _ = consume(45)
        guard position < bytes.count else { throw shape() }
        if consume(48) {} else {
            guard bytes[position] >= 49, bytes[position] <= 57 else { throw shape() }
            digits()
        }
        if consume(46) {
            let first = position
            digits()
            guard position > first else { throw shape() }
        }
        if consume(101) || consume(69) {
            if !consume(43) { _ = consume(45) }
            let first = position
            digits()
            guard position > first else { throw shape() }
        }
        return String(decoding: bytes[start..<position], as: UTF8.self)
    }

    private mutating func literal(_ text: String) throws {
        let expected = Array(text.utf8)
        guard bytes.count - position >= expected.count,
              bytes[position..<(position + expected.count)].elementsEqual(expected) else { throw shape() }
        position += expected.count
    }

    private mutating func digits() {
        while position < bytes.count, bytes[position] >= 48, bytes[position] <= 57 { position += 1 }
    }

    private mutating func whitespace() {
        while position < bytes.count, [9, 10, 13, 32].contains(bytes[position]) { position += 1 }
    }

    private mutating func consume(_ byte: UInt8) -> Bool {
        guard position < bytes.count, bytes[position] == byte else { return false }
        position += 1
        return true
    }
}
