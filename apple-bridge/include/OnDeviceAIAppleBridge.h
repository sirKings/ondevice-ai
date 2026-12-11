#ifndef ONDEVICE_AI_APPLE_BRIDGE_H
#define ONDEVICE_AI_APPLE_BRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Explicit ABI v1 values. They are not Kotlin or Swift enum ordinals. */
enum {
    ODA_APPLE_ABI_VERSION = 1,
    ODA_APPLE_MODE_ON_DEVICE = 1,
    ODA_APPLE_MODE_PRIVATE_CLOUD_COMPUTE = 2,
    ODA_APPLE_REQUEST_STATUS = 1,
    ODA_APPLE_REQUEST_COUNT = 2,
    ODA_APPLE_REQUEST_STREAM = 3,
    ODA_APPLE_REQUEST_CHECK_SCHEMA = 4,
    ODA_APPLE_REQUEST_COUNT_STRUCTURED = 5,
    ODA_APPLE_REQUEST_STREAM_STRUCTURED = 6,
    ODA_APPLE_EVENT_STATUS = 1,
    ODA_APPLE_EVENT_COUNT = 2,
    ODA_APPLE_EVENT_SCHEMA_SUPPORTED = 3,
    ODA_APPLE_EVENT_SCHEMA_UNSUPPORTED = 4,
    ODA_APPLE_EVENT_SNAPSHOT = 5,
    ODA_APPLE_EVENT_COMPLETED = 6,
    ODA_APPLE_EVENT_FAILURE = 7,
    ODA_APPLE_EVENT_DRAINED = 8,
    ODA_APPLE_AVAILABLE = 1,
    ODA_APPLE_UNSUPPORTED_DEVICE = 2,
    ODA_APPLE_NOT_READY = 3,
    ODA_APPLE_NOT_ENABLED = 4,
    ODA_APPLE_MISSING_ENTITLEMENT = 5,
    ODA_APPLE_QUOTA_EXHAUSTED = 6,
    ODA_APPLE_FAILURE_UNAVAILABLE = 1,
    ODA_APPLE_FAILURE_NETWORK = 2,
    ODA_APPLE_FAILURE_RATE_LIMITED = 3,
    ODA_APPLE_FAILURE_QUOTA_EXHAUSTED = 4,
    ODA_APPLE_FAILURE_AUTHENTICATION_FAILED = 5,
    ODA_APPLE_FAILURE_BLOCKED = 6,
    ODA_APPLE_FAILURE_INVALID_OUTPUT = 7,
    ODA_APPLE_FAILURE_CONTEXT_EXCEEDED = 8,
    ODA_APPLE_FAILURE_INVALID_REQUEST = 9,
    ODA_APPLE_FAILURE_PROTOCOL_VIOLATION = 10,
    ODA_APPLE_SCHEMA_UNSUPPORTED_SHAPE = 1,
    ODA_APPLE_SCHEMA_UNSUPPORTED_RANGE = 2,
    ODA_APPLE_SCHEMA_UNSUPPORTED_FEATURE = 3,
    ODA_APPLE_SCHEMA_UNAVAILABLE_BACKEND = 4,
    ODA_APPLE_DRAIN_FINISHED = 1,
    ODA_APPLE_DRAIN_CANCELLED = 2,
    ODA_APPLE_MAX_PROMPT_UTF8_BYTES = 1048576,
    ODA_APPLE_MAX_SCHEMA_UTF8_BYTES = 131072,
    ODA_APPLE_MAX_SNAPSHOT_UTF16_UNITS = 262144
};

/*
 * Callbacks are ordered and nonconcurrent for one operation; different operations
 * may callback concurrently on arbitrary threads. They may begin before start
 * returns. The callback must not throw across this C boundary or block waiting
 * for its own operation. Reentrant start/cancel calls are supported.
 *
 * bytes is borrowed only for this callback; copy it before returning. It contains
 * strict UTF-8, is length delimited (embedded NUL is allowed), and is nonnull only
 * for SNAPSHOT. The context remains caller-owned until DRAINED returns.
 *
 * STATUS: code=availability, value1=positive context capacity, value2=0.
 * COUNT: code=0, value1=nonnegative tokens, value2=1 exact / 0 estimated.
 * SCHEMA_SUPPORTED: all values zero.
 * SCHEMA_UNSUPPORTED: code=the explicit schema reason, other values zero.
 * SNAPSHOT: complete replacement text, other values zero.
 * COMPLETED: code=0, value1=input tokens, value2=output tokens; -1=unavailable.
 * FAILURE: code=the explicit privacy-safe failure reason, other values zero.
 * DRAINED: code=FINISHED or CANCELLED, other values zero. This occurs exactly
 * once after the native async task/session body has exited, including failures
 * and cancellation. No callback follows it. Cancellation can suppress a terminal
 * result, or race after one was already delivered; DRAINED always releases context.
 */
typedef void (*oda_apple_callback_t)(
    void * _Nullable context,
    uint64_t operation_id,
    int32_t event,
    int32_t code,
    int64_t value1,
    int64_t value2,
    const uint8_t * _Nullable bytes,
    uint64_t length
);

uint32_t oda_apple_abi_version(void);

/*
 * Inputs are copied before this function returns; lengths count UTF-8 bytes.
 * A null pointer is permitted only with length zero. Oversized buffers, malformed
 * UTF-8, invalid modes/kinds/entitlement flags and invalid stream output limits
 * produce FAILURE(INVALID_REQUEST), then DRAINED, without inference.
 * entitlement_configured must be 0 or 1; it cannot grant Apple's entitlement.
 * A valid callback is required. A nonzero ID accepts the operation. Zero rejects
 * it without callbacks (null callback or exhausted identifier space). Callers must
 * keep context alive until DRAINED, even after cancellation or terminal results.
 * The bridge fixes each operation's destination; it never chooses a fallback.
 */
uint64_t oda_apple_start(
    int32_t mode,
    int32_t entitlement_configured,
    int32_t request_kind,
    const uint8_t * _Nullable prompt,
    uint64_t prompt_length,
    const uint8_t * _Nullable schema,
    uint64_t schema_length,
    int32_t maximum_output_tokens,
    void * _Nullable context,
    oda_apple_callback_t _Nullable callback
);

/* Thread-safe, idempotent, nonblocking. Zero, unknown and drained IDs are no-ops. */
void oda_apple_cancel(uint64_t operation_id);

#ifdef __cplusplus
}
#endif
#endif
