# Typed structured output

This module derives a bounded JSON Schema from `kotlinx.serialization` descriptors,
strictly validates completed JSON, and offers typed prompt generation through the
existing local/cloud router. Explicit native-required mode negotiates compatible
constraints before counting or generation; the default remains validated prompt
generation.

```kotlin
@Serializable
data class StudyCard(val question: String, val answer: String, val tags: List<String> = emptyList())

val ai = StructuredAi(providers = listOf(localProvider, geminiProvider))
when (val result = ai.generate<StudyCard>("Create a card about photosynthesis")) {
    is StructuredResult.Success -> showCard(result.response.value)
    is StructuredResult.Failure -> handleFailure(result.error)
}
```

Apply the Kotlin serialization compiler plugin in the application and import the
types from `dev.ondevice.ai.structured`. Provider and application names above are
placeholders. The default routing policy is local-only, including token counting.
Explicitly authorize remote destinations with the existing routing policy; PCC
and Gemini retain independent identities and permissions.

## Schema contract

The initial profile supports nonrecursive serializable classes/objects, strings,
booleans, signed numeric primitives, chars, enums, lists, and nullable forms.
Objects are closed: unknown properties fail validation even when a serializer
uses `@JsonIgnoreUnknownKeys`. Wire names follow `@SerialName`; alternative
`@JsonNames` aliases are disabled. Requiredness follows descriptor optionality,
independently of nullability. A nullable field without a default is still required.
Default values are not copied into the schema; the serializer applies declared
defaults only for optional fields. `@Required` and `@Transient` follow the
serialization descriptor.

Maps, recursion, inline/value classes, unsigned types, contextual serializers,
and polymorphism are explicitly unsupported in this profile. Compilation rejects
unsupported or excessive descriptor graphs before generation. Schema depth,
nodes, property names, enum values, and total schema characters are bounded.
Custom serializers remain trusted application code: public descriptors cannot
prove whether a serializer actually follows its declared representation.

Integer output must use canonical decimal integer tokens and fit the exact Kotlin
type. Fractional/exponent spellings are rejected even when mathematically integral;
this is stricter than general JSON Schema integer semantics. `Long` values are
validated without conversion through `Double`. Float/Double values must be finite
and follow Kotlin's IEEE rounding behavior. `Char` is limited to a single valid
BMP Unicode scalar; unpaired surrogates are rejected.

## Decode and repair

Reusable schemas can validate or decode without inference:

```kotlin
val schema = structuredSchema<StudyCard>()
val result = schema.decode(jsonText, StructuredDecodingOptions(repairSyntax = false))
```

The strict reader bounds original text and value-tree depth/nodes, rejects duplicate
decoded keys, malformed Unicode/number syntax, comments, extra roots, and trailing
commas. Schema validation then rejects coercions such as a quoted integer or boolean.
Only a validated tree reaches the private strict serialization decoder.

Optional syntax repair removes one whole markdown fence and trailing commas outside
strings, then runs the same strict reader and validator again. It does not extract
JSON from prose, close truncated strings/containers, discard unknown properties,
coerce types, choose among duplicate keys, or invent missing values. A partial or
abnormally terminated provider stream never becomes typed success.

`decode` is synchronous bounded work. `StructuredAi` runs parsing, decoding, and
the optional application validation predicate on its processing dispatcher
(`Dispatchers.Default` by default). No partial typed values are published.
Expected output failures contain bounded reason codes and schema-defined JSON
pointers, without generated values, unknown key names, or serializer diagnostics.
Cancellation and unexpected serializer/validator errors propagate.

## Corrections and execution limits

By default one normally completed invalid response can trigger one self-correction.
Set `StructuredGenerationOptions(maxCorrectionAttempts = 0)` to disable corrections;
the hard configuration ceiling is three. The original task and compact schema are
included in every request, so the existing router counts their context cost.
Each correction adds the bounded prior response as encoded data and safe failure
codes. Corrections use only the originating provider, repeat availability/context
preflight, and have no provider fallback. If it becomes unavailable, the call fails.

Initial transient failures can use the original explicitly authorized routing
fallback. Refusal, authentication errors, malformed provider protocol, cancellation,
and output-budget exhaustion do not trigger self-correction. Output size is checked
while collecting upstream text, so an oversized response stops and drains its
provider. Generation options bound output tokens and correction count; decoding
options bound characters, depth, nodes, and reported issues.

`StructuredResponse` reports the final attempt, its usage (unknown stays null),
correction count, and whether syntax repair was used. Usage is not summed across
attempts. The application predicate can enforce domain rules after deserialization;
exceptions from that predicate propagate rather than requesting another generation.

## Native required mode

```kotlin
val result = ai.generate<StudyCard>(
    "Create a card about photosynthesis",
    options = StructuredGenerationOptions(mode = StructuredGenerationMode.NATIVE_REQUIRED),
)
```

The schema converts to the core's closed `JsonOutputConstraint` vocabulary. It
contains objects with explicit requiredness, homogeneous arrays, string enums,
booleans, bounded integers/numbers, and nullable values. It has fixed limits of
depth 16, 512 nodes, 128 total properties, 256 enum values, and 32,768 rendered
characters. This API does not accept arbitrary JSON Schema keywords.

The router checks exact schema compatibility after remote authorization and before
token counting. A capability flag alone is insufficient: the provider must implement
the native-constraint contract. Unsupported providers are excluded; a permitted
compatible provider can be selected under the original routing policy. Native-required
mode never removes the constraint or switches to prompt mode. Corrections keep the
same constraint and originating provider. Syntax repair is disabled in this mode,
even if the decoding options otherwise enable it; independent final validation
and application validation still run.

Current integrations:

- LiteRT-LM configures LLGuidance on the conversation and passes the JSON schema
  into per-request native decoding on Android and iOS.
- Gemini sends `responseMimeType` and `responseJsonSchema` through the authenticated
  proxy. The proxy must forward both fields without weakening them.
- Apple constructs runtime DynamicGenerationSchema values for on-device Foundation
  Models and PCC. Nullable schemas need iOS 26.4+; PCC needs iOS 27+ and its existing
  eligibility/entitlement. Auto-closed preview JSON is never treated as a complete
  result: the bridge collects and checks the final native content.
- The pinned ML Kit API needs its own generated class metadata, so it remains on
  the validated-prompt path and rejects arbitrary native-schema requests.

All current native adapters reject `Char` constraints and integer schemas permitting
values outside ±9,007,199,254,740,991. Consequently the full Kotlin `Long` schema
uses validated prompt mode; use an appropriate `Int` or an explicit string wire
representation for portable native guidance. Apple additionally rejects distinct
property/enum spellings that Swift treats as canonically equivalent. The LiteRT C
bridge preserves their exact UTF-8 identity.

Schema-aware counts remain explicitly estimated, including the schema and framing
allowance. Deterministic tests and SDK builds verify request configuration and
completion rules; licensed-model, eligible-device, and cloud/proxy acceptance tests
remain required before production support claims.
