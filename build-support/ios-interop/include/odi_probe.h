#ifndef ODI_PROBE_H
#define ODI_PROBE_H

#include <stdint.h>

typedef void (*odi_probe_callback)(void *context, int32_t value);

int32_t odi_probe_utf8_count(const char *text);
void odi_probe_start(void *context, odi_probe_callback callback);

#endif
