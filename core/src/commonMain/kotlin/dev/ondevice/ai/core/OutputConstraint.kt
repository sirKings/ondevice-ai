package dev.ondevice.ai.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A closed schema vocabulary. Arbitrary JSON Schema keywords cannot be silently discarded. */
public sealed interface JsonSchemaValue {
    public class Object(
        properties: List<JsonSchemaProperty>,
    ) : JsonSchemaValue {
        public val properties: List<JsonSchemaProperty> = properties.toList()
    }

    public class Array(
        public val items: JsonSchemaValue,
    ) : JsonSchemaValue

    /** An empty enum list means an unrestricted string. */
    public class String(
        enumValues: List<kotlin.String> = emptyList(),
    ) : JsonSchemaValue {
        public val enumValues: List<kotlin.String> = enumValues.toList()
    }

    public data object Boolean : JsonSchemaValue

    public class Integer(
        public val minimum: Long,
        public val maximum: Long,
    ) : JsonSchemaValue

    public class Number(
        public val minimum: Double,
        public val maximum: Double,
    ) : JsonSchemaValue

    public class Nullable(
        public val value: JsonSchemaValue,
    ) : JsonSchemaValue

    /** Kotlin Char wire semantics. A backend must explicitly support these semantics or reject them. */
    public data object Character : JsonSchemaValue
}

public class JsonSchemaProperty(
    public val name: String,
    public val value: JsonSchemaValue,
    public val required: Boolean = true,
)

/** Features requiring explicit backend compatibility rather than approximate enforcement. */
public enum class JsonConstraintRequirement {
    NULLABLE,
    WIDE_INTEGER,
    CHARACTER,
}

/**
 * An immutable, bounded schema generated from the closed vocabulary above.
 * Profiles are limited to depth 16, 512 nodes, 128 total properties, 256 enum values,
 * and 32,768 serialized characters. Construction errors are application configuration errors.
 */
public class JsonOutputConstraint(
    public val root: JsonSchemaValue,
) {
    public val schemaJson: String
    public val requirements: Set<JsonConstraintRequirement>

    init {
        val profile = ConstraintProfile()
        profile.check(root, 1)
        val rendered = root.toSchema().toString()
        require(rendered.length <= 32_768) { "Constraint schema exceeds the character budget" }
        schemaJson = rendered
        requirements = profile.requirements.toSet()
    }
}

public enum class ConstraintUnsupportedReason {
    UNSUPPORTED_SHAPE,
    UNSUPPORTED_RANGE,
    UNSUPPORTED_FEATURE,
    UNAVAILABLE_BACKEND,
}

/** A content-free compatibility result. Unsupported constraints must never become plain text implicitly. */
public sealed interface ConstraintSupport {
    public data object Supported : ConstraintSupport

    public data class Unsupported(
        public val reason: ConstraintUnsupportedReason,
    ) : ConstraintSupport
}

/**
 * Optional native-constraint contract. Query it only after routing authorization.
 * [checkConstraint] must not send prompts, start inference, or make network requests.
 * Implementations must honor [GenerationRequest.outputConstraint] during counting and
 * generation, reject unsupported direct calls, and keep the ordinary text path unchanged.
 */
public interface ConstrainedInferenceProvider : InferenceProvider {
    public suspend fun checkConstraint(constraint: JsonOutputConstraint): ConstraintSupport
}

private class ConstraintProfile {
    val requirements = mutableSetOf<JsonConstraintRequirement>()
    private var nodes = 0
    private var properties = 0
    private var enums = 0
    private var nameCharacters = 0L

    fun check(
        value: JsonSchemaValue,
        depth: Int,
    ) {
        require(depth <= 16 && ++nodes <= 512) { "Constraint schema exceeds the depth or node budget" }
        when (value) {
            is JsonSchemaValue.Object -> {
                require(value.properties.size <= 128 - properties) { "Constraint schema exceeds the property budget" }
                properties += value.properties.size
                val names = mutableSetOf<String>()
                for (property in value.properties) {
                    checkName(property.name)
                    require(names.add(property.name)) { "Constraint property names must be unique" }
                    check(property.value, depth + 1)
                }
            }
            is JsonSchemaValue.Array -> check(value.items, depth + 1)
            is JsonSchemaValue.String -> {
                require(value.enumValues.size <= 256 - enums) { "Constraint schema exceeds the enum budget" }
                enums += value.enumValues.size
                val names = mutableSetOf<String>()
                for (name in value.enumValues) {
                    checkName(name)
                    require(names.add(name)) { "Constraint enum values must be unique" }
                }
            }
            is JsonSchemaValue.Integer -> {
                require(value.minimum <= value.maximum) { "Constraint integer range is invalid" }
                if (value.minimum < -9_007_199_254_740_991L || value.maximum > 9_007_199_254_740_991L) {
                    requirements += JsonConstraintRequirement.WIDE_INTEGER
                }
            }
            is JsonSchemaValue.Number ->
                require(value.minimum.isFinite() && value.maximum.isFinite() && value.minimum <= value.maximum) {
                    "Constraint number range must be finite and ordered"
                }
            is JsonSchemaValue.Nullable -> {
                require(value.value !is JsonSchemaValue.Nullable) { "Constraint nullable wrappers must not be nested" }
                requirements += JsonConstraintRequirement.NULLABLE
                check(value.value, depth + 1)
            }
            JsonSchemaValue.Character -> requirements += JsonConstraintRequirement.CHARACTER
            JsonSchemaValue.Boolean -> Unit
        }
    }

    private fun checkName(name: String) {
        nameCharacters += name.length
        require(nameCharacters <= 32_768) { "Constraint names exceed the character budget" }
        var index = 0
        while (index < name.length) {
            val char = name[index++]
            if (char.isHighSurrogate()) {
                require(index < name.length && name[index++].isLowSurrogate()) { "Constraint names must contain valid Unicode" }
            } else {
                require(!char.isLowSurrogate()) { "Constraint names must contain valid Unicode" }
            }
        }
    }
}

private fun JsonSchemaValue.toSchema(): JsonObject =
    when (this) {
        is JsonSchemaValue.Object ->
            JsonObject(
                mapOf(
                    "type" to JsonPrimitive("object"),
                    "properties" to JsonObject(properties.associate { it.name to it.value.toSchema() }),
                    "required" to JsonArray(properties.filter { it.required }.map { JsonPrimitive(it.name) }),
                    "additionalProperties" to JsonPrimitive(false),
                ),
            )
        is JsonSchemaValue.Array -> JsonObject(mapOf("type" to JsonPrimitive("array"), "items" to items.toSchema()))
        is JsonSchemaValue.String ->
            JsonObject(
                buildMap {
                    put("type", JsonPrimitive("string"))
                    if (enumValues.isNotEmpty()) put("enum", JsonArray(enumValues.map(::JsonPrimitive)))
                },
            )
        JsonSchemaValue.Boolean -> JsonObject(mapOf("type" to JsonPrimitive("boolean")))
        is JsonSchemaValue.Integer ->
            JsonObject(
                mapOf(
                    "type" to JsonPrimitive("integer"),
                    "minimum" to JsonPrimitive(minimum),
                    "maximum" to JsonPrimitive(maximum),
                ),
            )
        is JsonSchemaValue.Number ->
            JsonObject(
                mapOf(
                    "type" to JsonPrimitive("number"),
                    "minimum" to JsonPrimitive(minimum),
                    "maximum" to JsonPrimitive(maximum),
                ),
            )
        is JsonSchemaValue.Nullable ->
            JsonObject(
                mapOf(
                    "anyOf" to JsonArray(listOf(value.toSchema(), JsonObject(mapOf("type" to JsonPrimitive("null"))))),
                ),
            )
        JsonSchemaValue.Character ->
            JsonObject(
                mapOf(
                    "type" to JsonPrimitive("string"),
                    "minLength" to JsonPrimitive(1),
                    "maxLength" to JsonPrimitive(1),
                ),
            )
    }
