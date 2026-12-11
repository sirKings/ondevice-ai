#include "odi_probe.h"

extern int32_t odi_probe_swift_utf8_count(const char *text);
extern void odi_probe_swift_start(void *context, odi_probe_callback callback);

int32_t odi_probe_utf8_count(const char *text) {
    return odi_probe_swift_utf8_count(text);
}

void odi_probe_start(void *context, odi_probe_callback callback) {
    odi_probe_swift_start(context, callback);
}
