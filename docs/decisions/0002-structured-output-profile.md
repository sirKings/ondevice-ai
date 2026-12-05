# Structured output: strict portable profile before native bridges

Status: shared engine and bounded native negotiation implemented; device acceptance remains open.

Typed success requires a normally completed provider response, bounded strict JSON
parsing, independent schema validation, and successful Kotlin deserialization.
Syntax repair is deliberately limited to whole markdown fences and trailing commas.
Missing values, unknown properties, duplicate keys, truncation, and semantic type
mismatches cannot be repaired into success.

The schema profile follows the declared `SerialDescriptor` representation and
supports closed nonrecursive objects, scalar primitives, enums, lists, nullability,
and descriptor optionality. It rejects maps, polymorphism, contextual and inline
descriptors. Public serialization APIs cannot identify every custom serializer or
prove descriptor consistency, so custom serializer code remains trusted.

Strict kotlinx.serialization options alone do not establish the output contract:
tree parsing overwrites duplicate object keys, and typed decoding accepts some
quoted primitive coercions. A separate reader checks decoded-key uniqueness,
Unicode, exact JSON token grammar, tree size/depth, and extra roots before creating
a tree. Independent schema validation then checks types and exact signed-integer
bounds. Integer tokens use decimal notation without fraction/exponent spellings;
this explicit wire profile is stricter than general JSON Schema integer semantics.

Native guidance cannot safely be represented as one unconditional capability:

- Apple dynamic schemas support runtime guidance, but `GeneratedContent` uses
  `Double` numbers. A model-free probe of `9007199254740993` serialized it as
  `9007199254740992`; full-domain Kotlin Long guidance needs explicit rejection or
  another representation. Partial content also produces closed JSON while
  `isComplete` is false. A bridge must distinguish previews from complete final data.
- The pinned ML Kit typed API requires its own generated class metadata and has
  no public arbitrary-runtime-schema streaming parameter.
- LiteRT-LM requires both a configured constraint provider and per-request schema;
  merely supplying a schema can otherwise be ignored.
- Gemini documents unsupported or ignored JSON Schema keywords.

`StructuredAi` retains explicitly described validated-prompt generation and adds
native-required mode. Its closed typed vocabulary prevents arbitrary unsupported
keywords from being dropped. Authorization precedes compatibility checks; rejected
schemas never become plain-text requests. LiteRT, Gemini, and Apple bridge actual
native constraints, use explicit schema-aware count estimates, and preserve final
shared validation. Native-required mode disables syntax repair. ML Kit's pinned
runtime-schema limitation remains explicit.

All current native adapters reject Char and integer ranges outside the safe
53-bit integer envelope. The C bridge preserves Unicode byte identity; Foundation
Models rejects canonically equivalent property/enum names that Swift treats as
equal. Apple checks collected final completeness rather than trusting previews.
Licensed-model/device and cloud/proxy acceptance tests remain production gates.

Self-correction is a distinct operation after normal generation, not transport
fallback. It is bounded, uses the same provider, repeats routing preflight, and
never introduces another remote destination. The previous response is bounded
and encoded as data. Refusal, transport/protocol failure, cancellation, and budget
exhaustion cannot trigger this correction loop.

Pinned primary references:

- [Serialization descriptor contract](https://github.com/Kotlin/kotlinx.serialization/blob/v1.13.0/core/commonMain/src/kotlinx/serialization/descriptors/SerialDescriptor.kt)
- [JSON tree reader](https://github.com/Kotlin/kotlinx.serialization/blob/v1.13.0/formats/json/commonMain/src/kotlinx/serialization/json/internal/JsonTreeReader.kt)
- [Primitive decoding](https://github.com/Kotlin/kotlinx.serialization/blob/v1.13.0/formats/json/commonMain/src/kotlinx/serialization/json/internal/StreamingJsonDecoder.kt)
- [Apple dynamic guided generation](https://developer.apple.com/documentation/foundationmodels/generating-swift-data-structures-with-guided-generation)
- [Apple stream final collection](https://developer.apple.com/documentation/foundationmodels/languagemodelsession/responsestream/collect())
- [ML Kit typed request](https://developers.google.com/android/reference/kotlin/com/google/mlkit/genai/prompt/GenerateTypedContentRequest)
- [LiteRT response format](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/kotlin/java/com/google/ai/edge/litertlm/ResponseFormat.kt)
- [Gemini structured output limitations](https://aistudio.google.com/docs/structured-output#json-schema-support)
