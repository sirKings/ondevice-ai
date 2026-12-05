package dev.ondevice.ai.structured

import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.JsonSchemaProperty
import dev.ondevice.ai.core.JsonSchemaValue
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer

/** Compiles the declared serialized representation without reflection. */
public fun <T> structuredSchema(
    serializer: KSerializer<T>,
    limits: SchemaLimits = SchemaLimits(),
): StructuredSchema<T> {
    val shape = SchemaCompiler(limits).compile(serializer.descriptor)
    val schema = JsonObject(mapOf("\$schema" to JsonPrimitive("https://json-schema.org/draft/2020-12/schema")) + shape.toJsonSchema())
    if (schema.toString().length > limits.maxSchemaCharacters) unsupported(UnsupportedSchemaReason.SIZE_LIMIT)
    return StructuredSchema(serializer, schema, shape)
}

/** Compiles a serializer generated for [T] using the same portable schema profile. */
public inline fun <reified T> structuredSchema(limits: SchemaLimits = SchemaLimits()): StructuredSchema<T> =
    structuredSchema(serializer<T>(), limits)

/**
 * A closed, nonrecursive schema and its trusted application serializer.
 *
 * Validation checks JSON token types before a serializer can coerce them. Integer
 * values use decimal integer notation without a fraction or exponent. Descriptor
 * metadata describes a serializer's declared representation; it cannot establish
 * whether a custom serializer follows that declaration.
 */
public class StructuredSchema<T> internal constructor(
    internal val serializer: KSerializer<T>,
    public val jsonSchema: JsonObject,
    private val shape: SchemaShape,
) {
    /** Converts the declared wire shape to the bounded native-constraint vocabulary. */
    public fun toOutputConstraint(): JsonOutputConstraint = JsonOutputConstraint(shape.toNativeValue())

    /** Validates a parsed tree without including generated keys or values in issues. */
    public fun validate(
        element: JsonElement,
        limits: StructuredOutputLimits = StructuredOutputLimits(),
    ): List<ValidationIssue> {
        val validation = SchemaValidation(limits)
        validation.check(shape, element, "", 1)
        return validation.issues.toList()
    }
}

private fun SchemaShape.toNativeValue(): JsonSchemaValue =
    when (this) {
        is SchemaShape.Nullable -> JsonSchemaValue.Nullable(value.toNativeValue())
        is SchemaShape.Object ->
            JsonSchemaValue.Object(
                properties.map { JsonSchemaProperty(it.name, it.shape.toNativeValue(), it.required) },
            )
        is SchemaShape.Array -> JsonSchemaValue.Array(element.toNativeValue())
        is SchemaShape.Enum -> JsonSchemaValue.String(names)
        is SchemaShape.Primitive ->
            when (kind) {
                PrimitiveKind.STRING -> JsonSchemaValue.String()
                PrimitiveKind.CHAR -> JsonSchemaValue.Character
                PrimitiveKind.BOOLEAN -> JsonSchemaValue.Boolean
                PrimitiveKind.BYTE -> JsonSchemaValue.Integer(Byte.MIN_VALUE.toLong(), Byte.MAX_VALUE.toLong())
                PrimitiveKind.SHORT -> JsonSchemaValue.Integer(Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong())
                PrimitiveKind.INT -> JsonSchemaValue.Integer(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                PrimitiveKind.LONG -> JsonSchemaValue.Integer(Long.MIN_VALUE, Long.MAX_VALUE)
                PrimitiveKind.FLOAT ->
                    JsonSchemaValue.Number(
                        (-Float.MAX_VALUE).toString().toDouble(),
                        Float.MAX_VALUE.toString().toDouble(),
                    )
                PrimitiveKind.DOUBLE -> JsonSchemaValue.Number(-Double.MAX_VALUE, Double.MAX_VALUE)
            }
    }

internal sealed interface SchemaShape {
    data class Nullable(
        val value: SchemaShape,
    ) : SchemaShape

    data class Object(
        val properties: List<SchemaProperty>,
    ) : SchemaShape

    data class Array(
        val element: SchemaShape,
    ) : SchemaShape

    data class Primitive(
        val kind: PrimitiveKind,
    ) : SchemaShape

    data class Enum(
        val names: List<String>,
    ) : SchemaShape
}

internal data class SchemaProperty(
    val name: String,
    val shape: SchemaShape,
    val required: Boolean,
)

@OptIn(ExperimentalSerializationApi::class)
private class SchemaCompiler(
    private val limits: SchemaLimits,
) {
    private val stack = mutableListOf<SerialDescriptor>()
    private var nodes = 0
    private var properties = 0
    private var enumValues = 0
    private var nameCharacters = 0L

    fun compile(
        descriptor: SerialDescriptor,
        depth: Int = 1,
    ): SchemaShape {
        if (depth > limits.maxDepth) unsupported(UnsupportedSchemaReason.DEPTH_LIMIT)
        if (++nodes > limits.maxNodes) unsupported(UnsupportedSchemaReason.SIZE_LIMIT)
        if (stack.any { it === descriptor }) unsupported(UnsupportedSchemaReason.RECURSION)
        if (descriptor.isInline) unsupported(UnsupportedSchemaReason.UNSUPPORTED_KIND)
        stack += descriptor
        try {
            val value =
                when (val kind = descriptor.kind) {
                    is PrimitiveKind -> {
                        if (descriptor.elementsCount != 0) unsupported(UnsupportedSchemaReason.INVALID_DESCRIPTOR)
                        SchemaShape.Primitive(kind)
                    }

                    SerialKind.ENUM -> compileEnum(descriptor)
                    StructureKind.CLASS, StructureKind.OBJECT -> compileObject(descriptor, depth)
                    StructureKind.LIST -> {
                        if (descriptor.elementsCount != 1) unsupported(UnsupportedSchemaReason.INVALID_DESCRIPTOR)
                        SchemaShape.Array(compile(descriptor.getElementDescriptor(0), depth + 1))
                    }

                    else -> unsupported(UnsupportedSchemaReason.UNSUPPORTED_KIND)
                }
            return if (descriptor.isNullable) SchemaShape.Nullable(value) else value
        } finally {
            stack.removeAt(stack.lastIndex)
        }
    }

    private fun compileObject(
        descriptor: SerialDescriptor,
        depth: Int,
    ): SchemaShape.Object {
        val size = descriptor.elementsCount
        if (size < 0) unsupported(UnsupportedSchemaReason.INVALID_DESCRIPTOR)
        if (size > limits.maxProperties - properties) unsupported(UnsupportedSchemaReason.SIZE_LIMIT)
        properties += size
        val names = mutableSetOf<String>()
        val fields =
            List(size) { index ->
                val name = descriptor.getElementName(index)
                accountName(name)
                if (!names.add(name)) unsupported(UnsupportedSchemaReason.INVALID_DESCRIPTOR)
                SchemaProperty(
                    name,
                    compile(descriptor.getElementDescriptor(index), depth + 1),
                    !descriptor.isElementOptional(index),
                )
            }
        return SchemaShape.Object(fields)
    }

    private fun compileEnum(descriptor: SerialDescriptor): SchemaShape.Enum {
        val size = descriptor.elementsCount
        if (size <= 0) unsupported(UnsupportedSchemaReason.INVALID_DESCRIPTOR)
        if (size > limits.maxEnumValues - enumValues) unsupported(UnsupportedSchemaReason.SIZE_LIMIT)
        enumValues += size
        val names =
            List(size) { index ->
                descriptor.getElementName(index).also(::accountName)
            }
        if (names.toSet().size != size) unsupported(UnsupportedSchemaReason.INVALID_DESCRIPTOR)
        return SchemaShape.Enum(names)
    }

    private fun accountName(name: String) {
        nameCharacters += name.length
        if (nameCharacters > limits.maxSchemaCharacters) unsupported(UnsupportedSchemaReason.SIZE_LIMIT)
        // A descriptor name must be representable as an unambiguous JSON string.
        if (!name.hasPairedSurrogates()) unsupported(UnsupportedSchemaReason.INVALID_DESCRIPTOR)
    }
}

private fun unsupported(reason: UnsupportedSchemaReason): Nothing = throw UnsupportedSchemaException(reason)

private fun SchemaShape.toJsonSchema(): JsonObject =
    when (this) {
        is SchemaShape.Nullable ->
            JsonObject(
                mapOf(
                    "anyOf" to JsonArray(listOf(value.toJsonSchema(), JsonObject(mapOf("type" to JsonPrimitive("null"))))),
                ),
            )

        is SchemaShape.Object -> {
            val fields = properties.associate { it.name to it.shape.toJsonSchema() }
            val required = properties.filter { it.required }.map { JsonPrimitive(it.name) }
            JsonObject(
                mapOf(
                    "type" to JsonPrimitive("object"),
                    "properties" to JsonObject(fields),
                    "required" to JsonArray(required),
                    "additionalProperties" to JsonPrimitive(false),
                ),
            )
        }

        is SchemaShape.Array -> JsonObject(mapOf("type" to JsonPrimitive("array"), "items" to element.toJsonSchema()))
        is SchemaShape.Enum -> JsonObject(mapOf("type" to JsonPrimitive("string"), "enum" to JsonArray(names.map(::JsonPrimitive))))
        is SchemaShape.Primitive -> {
            val constraints =
                when (kind) {
                    PrimitiveKind.STRING -> mapOf("type" to JsonPrimitive("string"))
                    PrimitiveKind.CHAR ->
                        mapOf("type" to JsonPrimitive("string"), "minLength" to JsonPrimitive(1), "maxLength" to JsonPrimitive(1))

                    PrimitiveKind.BOOLEAN -> mapOf("type" to JsonPrimitive("boolean"))
                    PrimitiveKind.BYTE -> integerSchema(Byte.MIN_VALUE.toLong(), Byte.MAX_VALUE.toLong())
                    PrimitiveKind.SHORT -> integerSchema(Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong())
                    PrimitiveKind.INT -> integerSchema(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                    PrimitiveKind.LONG -> integerSchema(Long.MIN_VALUE, Long.MAX_VALUE)
                    PrimitiveKind.FLOAT ->
                        mapOf(
                            "type" to JsonPrimitive("number"),
                            "minimum" to JsonPrimitive(-Float.MAX_VALUE),
                            "maximum" to JsonPrimitive(Float.MAX_VALUE),
                        )

                    PrimitiveKind.DOUBLE ->
                        mapOf(
                            "type" to JsonPrimitive("number"),
                            "minimum" to JsonPrimitive(-Double.MAX_VALUE),
                            "maximum" to JsonPrimitive(Double.MAX_VALUE),
                        )
                }
            JsonObject(constraints)
        }
    }

private fun integerSchema(
    minimum: Long,
    maximum: Long,
): Map<String, JsonElement> =
    mapOf(
        "type" to JsonPrimitive("integer"),
        "minimum" to JsonPrimitive(minimum),
        "maximum" to JsonPrimitive(maximum),
        "description" to JsonPrimitive("Use decimal integer notation without a fraction or exponent."),
    )

private class SchemaValidation(
    private val limits: StructuredOutputLimits,
) {
    val issues = mutableListOf<ValidationIssue>()
    private var nodes = 0
    private var characters = 0L
    private var stopped = false

    fun check(
        shape: SchemaShape,
        element: JsonElement,
        path: String,
        depth: Int,
    ) {
        if (stopped || issues.size >= limits.maxIssues) return
        if (depth > limits.maxDepth || ++nodes > limits.maxNodes) {
            limit(path)
            return
        }
        if (shape is SchemaShape.Nullable) {
            if (element === JsonNull) {
                charge(4, path)
            } else {
                checkValue(shape.value, element, path, depth)
            }
        } else {
            checkValue(shape, element, path, depth)
        }
    }

    private fun checkValue(
        shape: SchemaShape,
        element: JsonElement,
        path: String,
        depth: Int,
    ) {
        when (shape) {
            is SchemaShape.Object -> {
                if (element !is JsonObject) return mismatch(path)
                if (!charge(2L + (element.size - 1).coerceAtLeast(0), path)) return
                for (field in shape.properties) {
                    if (stopped || issues.size >= limits.maxIssues) return
                    if (field.required && field.name !in element) issue(pointer(path, field.name), ValidationIssueReason.MISSING_PROPERTY)
                }
                val fields = shape.properties.associateBy { it.name }
                for ((name, value) in element) {
                    if (stopped || issues.size >= limits.maxIssues) return
                    if (!chargeString(name, path) || !charge(1, path)) return
                    val field = fields[name]
                    if (field == null) {
                        issue(path, ValidationIssueReason.UNKNOWN_PROPERTY)
                    } else {
                        check(field.shape, value, pointer(path, field.name), depth + 1)
                    }
                }
            }

            is SchemaShape.Array -> {
                if (element !is JsonArray) return mismatch(path)
                if (!charge(2L + (element.size - 1).coerceAtLeast(0), path)) return
                for ((index, value) in element.withIndex()) {
                    if (stopped || issues.size >= limits.maxIssues) return
                    check(shape.element, value, "$path/$index", depth + 1)
                }
            }

            is SchemaShape.Enum -> {
                if (element !is JsonPrimitive || !element.isString) return mismatch(path)
                if (!chargeString(element.content, path)) return
                if (element.content !in shape.names) issue(path, ValidationIssueReason.INVALID_VALUE)
            }

            is SchemaShape.Primitive -> checkPrimitive(shape.kind, element, path)
            is SchemaShape.Nullable -> error("Nullable schema is handled before its value")
        }
    }

    private fun checkPrimitive(
        kind: PrimitiveKind,
        element: JsonElement,
        path: String,
    ) {
        if (element !is JsonPrimitive || element === JsonNull) return mismatch(path)
        val string = kind == PrimitiveKind.STRING || kind == PrimitiveKind.CHAR
        if (element.isString != string) return mismatch(path)
        val content = element.content
        if (string) {
            if (!chargeString(content, path)) return
            if (kind == PrimitiveKind.CHAR && (content.length != 1 || content[0] in '\uD800'..'\uDFFF')) {
                issue(path, ValidationIssueReason.INVALID_VALUE)
            }
            return
        }
        if (!charge(content.length.toLong(), path)) return
        val valid =
            when (kind) {
                PrimitiveKind.BOOLEAN -> content == "true" || content == "false"
                PrimitiveKind.BYTE -> integerIn(content, Byte.MIN_VALUE.toLong(), Byte.MAX_VALUE.toLong())
                PrimitiveKind.SHORT -> integerIn(content, Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong())
                PrimitiveKind.INT -> integerIn(content, Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                PrimitiveKind.LONG -> integerIn(content, Long.MIN_VALUE, Long.MAX_VALUE)
                PrimitiveKind.FLOAT -> content.isJsonNumber() && content.toFloatOrNull()?.isFinite() == true
                PrimitiveKind.DOUBLE -> content.isJsonNumber() && content.toDoubleOrNull()?.isFinite() == true
                PrimitiveKind.STRING, PrimitiveKind.CHAR -> false
            }
        if (!valid) issue(path, ValidationIssueReason.INVALID_VALUE)
    }

    private fun mismatch(path: String) = issue(path, ValidationIssueReason.TYPE_MISMATCH)

    private fun issue(
        path: String,
        reason: ValidationIssueReason,
    ) {
        if (!stopped && issues.size < limits.maxIssues) issues += ValidationIssue(path, reason)
    }

    private fun limit(path: String) {
        issue(path, ValidationIssueReason.LIMIT_EXCEEDED)
        stopped = true
    }

    private fun charge(
        amount: Long,
        path: String,
    ): Boolean {
        if (amount > limits.maxCharacters.toLong() - characters) {
            limit(path)
            return false
        }
        characters += amount
        return true
    }

    private fun chargeString(
        value: String,
        path: String,
    ): Boolean {
        if (!charge(value.length.toLong() + 2, path)) return false
        if (!value.hasPairedSurrogates()) {
            issue(path, ValidationIssueReason.INVALID_VALUE)
            return false
        }
        for (char in value) {
            val extra =
                when (char) {
                    '"', '\\', '\b', '\u000C', '\n', '\r', '\t' -> 1L
                    in '\u0000'..'\u001F' -> 5L
                    else -> 0L
                }
            if (extra != 0L && !charge(extra, path)) return false
        }
        return true
    }
}

private fun integerIn(
    value: String,
    minimum: Long,
    maximum: Long,
): Boolean {
    if (!value.isDecimalInteger()) return false
    val number = value.toLongOrNull() ?: return false
    return number in minimum..maximum
}

private fun String.isDecimalInteger(): Boolean {
    if (isEmpty()) return false
    val start = if (this[0] == '-') 1 else 0
    if (start == length) return false
    if (this[start] == '0') return start + 1 == length
    if (this[start] !in '1'..'9') return false
    return (start + 1 until length).all { this[it] in '0'..'9' }
}

private fun String.isJsonNumber(): Boolean {
    if (isEmpty()) return false
    var index = if (this[0] == '-') 1 else 0
    if (index == length) return false
    if (this[index] == '0') {
        index++
    } else {
        if (this[index] !in '1'..'9') return false
        while (index < length && this[index] in '0'..'9') index++
    }
    if (index < length && this[index] == '.') {
        index++
        val start = index
        while (index < length && this[index] in '0'..'9') index++
        if (index == start) return false
    }
    if (index < length && (this[index] == 'e' || this[index] == 'E')) {
        index++
        if (index < length && (this[index] == '+' || this[index] == '-')) index++
        val start = index
        while (index < length && this[index] in '0'..'9') index++
        if (index == start) return false
    }
    return index == length
}

private fun String.hasPairedSurrogates(): Boolean {
    var index = 0
    while (index < length) {
        val char = this[index++]
        if (char in '\uD800'..'\uDBFF') {
            if (index == length || this[index++] !in '\uDC00'..'\uDFFF') return false
        } else if (char in '\uDC00'..'\uDFFF') {
            return false
        }
    }
    return true
}

private fun pointer(
    parent: String,
    name: String,
): String = "$parent/${name.replace("~", "~0").replace("/", "~1")}"
