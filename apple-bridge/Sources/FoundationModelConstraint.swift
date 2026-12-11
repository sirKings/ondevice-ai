// Prototype copy of the native Foundation Models schema mapping.
import Foundation
import FoundationModels

@available(iOS 26.0, macOS 26.0, *)
internal func foundationModelSchema(_ schema: NativeConstraintSchema, supportsNull: Bool) throws -> GenerationSchema {
    if schema.hasNullable && !supportsNull { throw NativeConstraintFailure(.unsupportedFeature) }
    var builder = FoundationSchemaBuilder()
    return try GenerationSchema(root: builder.build(schema.root), dependencies: [])
}

@available(iOS 26.0, macOS 26.0, *)
private struct FoundationSchemaBuilder {
    private var identifier = 0

    mutating func build(_ value: NativeConstraintNode) throws -> DynamicGenerationSchema {
        identifier += 1
        let name = "KmpShape\(identifier)"
        switch value {
        case let .object(properties):
            // Foundation Models' Swift dictionaries cannot distinguish these
            // wire names reliably; the C runtime can preserve their UTF-8 bytes.
            guard Set(properties.map(\.name)).count == properties.count else { throw NativeConstraintFailure(.unsupportedShape) }
            var mapped: [DynamicGenerationSchema.Property] = []
            for property in properties {
                mapped.append(.init(name: property.name, schema: try build(property.value), isOptional: !property.required))
            }
            // Explicit-nil mode changes optional properties into required nullable
            // properties. Nullable values instead use a separate union schema.
            return .init(name: name, properties: mapped)
        case let .array(item): return .init(arrayOf: try build(item))
        case let .string(values):
            if let values {
                guard Set(values).count == values.count else { throw NativeConstraintFailure(.unsupportedShape) }
                return .init(type: String.self, guides: [.anyOf(values)])
            }
            return .init(type: String.self)
        case .boolean: return .init(type: Bool.self)
        case let .integer(minimum, maximum):
            return .init(type: Int.self, guides: [.minimum(minimum), .maximum(maximum)])
        case let .number(minimum, maximum):
            return .init(type: Double.self, guides: [.minimum(minimum), .maximum(maximum)])
        case let .nullable(wrapped):
            guard #available(iOS 26.4, macOS 26.4, *) else { throw NativeConstraintFailure(.unsupportedFeature) }
            return .init(name: name, anyOf: [try build(wrapped), .null])
        }
    }
}

/// Includes the injected schema and an explicit framing reserve. The native API
/// does not expose one exact total for the fresh prompt plus its schema framing.
internal func estimatedStructuredTokens(prompt: String, schemaJson: String) throws -> Int32 {
    let (size, overflow) = prompt.utf8.count.addingReportingOverflow(schemaJson.utf8.count)
    let (reserved, reserveOverflow) = size.addingReportingOverflow(64)
    guard !overflow, !reserveOverflow, let bounded = Int32(exactly: reserved), bounded >= 0 else {
        throw NativeConstraintFailure(.unsupportedRange)
    }
    return bounded
}

@available(iOS 26.0, macOS 26.0, *)
internal func completeStructuredJSON(_ content: GeneratedContent) throws -> String {
    guard content.isComplete else { throw NativeFailure(reason: .invalidOutput) }
    return content.jsonString
}
