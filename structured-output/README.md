# Typed structured output

This module derives a bounded JSON Schema from `kotlinx.serialization` descriptors,
strictly validates completed JSON, and offers typed prompt generation through the
existing local/cloud router. Native guided decoding is a separate adapter stage;
this module does not advertise prompt instructions as native constraints.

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

## Native guidance follow-up

Native support needs explicit per-backend schema negotiation and final-content
handling. Apple `GeneratedContent` represents numbers as `Double` and can round
integers outside the safe integer range; partial previews may serialize as closed
JSON while remaining incomplete. ML Kit's pinned typed API requires its own
generated class metadata. LiteRT requires both a constraint provider and a request
constraint, and Gemini ignores some schema keywords. These differences must not
be silently hidden behind a generic native capability. The shared validator remains
mandatory when native bridges are added.
