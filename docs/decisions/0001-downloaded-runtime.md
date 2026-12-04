# Downloaded-model runtime: initial LiteRT-LM binding

Status: provisional implementation choice; device acceptance remains open.

We need one app-managed runtime on Android and iOS alongside OS-provided models.
The first binding targets the pinned official LiteRT-LM 0.20.0 release. Android
has an official AAR and iOS has a checksum-pinned XCFramework. Both expose local
CPU generation and native per-request output caps. No model weights are bundled.

The implementation deliberately owns lifecycle, callback buffering, and cancellation.
The Kotlin convenience Flow ignores failed callback offers and does not stop native
work on collection cancellation. The Swift convenience stream is unbounded and
does not connect termination to native cancellation. Android therefore uses the
callback API; Swift uses the packaged C API with explicit cancel, drain, and delete.
Native initialization may block until SDK completion, so cancellation waits for
safe cleanup instead of claiming a hard response-time guarantee.

The portable contract advertises text generation and streaming only. It does not
claim constrained decoding, embeddings, exact complete-request token counting,
or a portable reason for normal completion. Those require separate capability
and compatibility work. The adapter does not advertise a model as ready merely
because its file has been installed.

llama.cpp remains a candidate behind the same provider boundary. Its tokenizer,
explicit decode loop, grammar, and embedding surface are useful, but the evaluated
mobile packaging requires owning Android JNI/AAR integration. Packaging effort
is the reason for choosing LiteRT-LM first; this is not a measured performance,
energy, quality, or model-ecosystem comparison. Future bindings need not replace
the shared router, resource admission, model store, or session contracts.

Before production support, publish licensed model fixtures and a compatibility
matrix; validate Android ARM64 and iOS device generation, runtime/framework
embedding, repeated load/unload, cancellation under load, context/output caps,
memory peaks, battery/thermal behavior, and failure recovery. Simulator/host tests
prove contract behavior, not model execution quality or a device performance envelope.

Pinned primary references:

- [LiteRT-LM 0.20.0 Android Engine](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/kotlin/java/com/google/ai/edge/litertlm/Engine.kt)
- [Android Conversation](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/kotlin/java/com/google/ai/edge/litertlm/Conversation.kt)
- [Swift package and binary checksums](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/Package.swift)
- [Swift Conversation](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/swift/Conversation.swift)
- [C conversation ownership and cancellation](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/c/conversation.h)
