#ifndef ONDEVICE_AI_ONNX_BRIDGE_H
#define ONDEVICE_AI_ONNX_BRIDGE_H
#include <stddef.h>
#include <stdint.h>

typedef struct OAIOnnxSession OAIOnnxSession;
typedef struct OAIOnnxRun OAIOnnxRun;
enum { OAI_ORT_OK = 0, OAI_ORT_INVALID = 1, OAI_ORT_UNAVAILABLE = 2, OAI_ORT_PROTOCOL = 3 };

int32_t OAIOnnxLoad(const char *path, const char *runtime_version, int32_t dimensions,
                    int32_t vocabulary_size, int32_t maximum_tokens, int32_t padded,
                    int32_t threads, const char *ids_name, const char *mask_name,
                    const char *types_name, const char *output_name, OAIOnnxSession **out);
void OAIOnnxDeleteSession(OAIOnnxSession *session);
int32_t OAIOnnxPrepare(OAIOnnxSession *session, const int64_t *ids, const int64_t *mask,
                       const int64_t *types, int32_t sequence, OAIOnnxRun **out);
int32_t OAIOnnxExecute(OAIOnnxRun *run);
int32_t OAIOnnxCancel(OAIOnnxRun *run);
const float *OAIOnnxOutput(OAIOnnxRun *run);
void OAIOnnxDeleteRun(OAIOnnxRun *run);
#endif
