package dev.ondevice.ai.structured

/** Aggregate compilation budgets. Unsupported or excessive schemas fail before inference. */
public class SchemaLimits(
    public val maxDepth: Int = 16,
    public val maxNodes: Int = 512,
    public val maxProperties: Int = 128,
    public val maxEnumValues: Int = 256,
    public val maxSchemaCharacters: Int = 32_768,
) {
    init {
        require(maxDepth in 1..128) { "Schema depth must be between 1 and 128" }
        require(maxNodes > 0 && maxProperties > 0 && maxEnumValues > 0 && maxSchemaCharacters > 0) {
            "Schema budgets must be positive"
        }
    }
}

public enum class UnsupportedSchemaReason {
    UNSUPPORTED_KIND,
    RECURSION,
    DEPTH_LIMIT,
    SIZE_LIMIT,
    INVALID_DESCRIPTOR,
}

/** Configuration failure, without arbitrary serializer diagnostics or user content. */
public class UnsupportedSchemaException(
    public val reason: UnsupportedSchemaReason,
) : IllegalArgumentException("Unsupported output schema: $reason")

/** Bounds original text, parsed value-tree depth/nodes, and reported validation issues. Root depth is one. */
public class StructuredOutputLimits(
    public val maxCharacters: Int = 262_144,
    public val maxDepth: Int = 32,
    public val maxNodes: Int = 10_000,
    public val maxIssues: Int = 16,
) {
    init {
        require(maxDepth in 1..128) { "JSON depth must be between 1 and 128" }
        require(maxCharacters > 0 && maxNodes > 0 && maxIssues > 0) { "Output budgets must be positive" }
    }
}

public enum class ValidationIssueReason {
    TYPE_MISMATCH,
    MISSING_PROPERTY,
    UNKNOWN_PROPERTY,
    INVALID_VALUE,
    LIMIT_EXCEEDED,
}

/** A JSON pointer containing only schema-defined names and array indices, never generated values or unknown keys. */
public data class ValidationIssue(
    public val path: String,
    public val reason: ValidationIssueReason,
)

public enum class StructuredOutputFailureReason {
    MALFORMED_JSON,
    DUPLICATE_PROPERTY,
    LIMIT_EXCEEDED,
    SCHEMA_VIOLATION,
    DESERIALIZATION_FAILED,
    APPLICATION_VALIDATION,
}

/** Repairs only whole markdown fences and syntactic trailing commas. No missing values are invented. */
public class StructuredDecodingOptions(
    public val repairSyntax: Boolean = true,
    public val limits: StructuredOutputLimits = StructuredOutputLimits(),
)

public sealed interface StructuredDecodeResult<out T> {
    public data class Success<T>(
        public val value: T,
        public val repaired: Boolean,
    ) : StructuredDecodeResult<T>

    public class Failure(
        public val reason: StructuredOutputFailureReason,
        issues: List<ValidationIssue> = emptyList(),
    ) : StructuredDecodeResult<Nothing> {
        public val issues: List<ValidationIssue> = issues.toList()
    }
}
