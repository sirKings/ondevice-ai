#include "OnnxBridge.h"
#include <onnxruntime/onnxruntime_c_api.h>
#include <stdlib.h>
#include <string.h>

struct OAIOnnxSession {
    const OrtApi *api;
    OrtEnv *environment;
    OrtSession *session;
    char *names[3];
    char *output_name;
    size_t inputs;
    int32_t dimensions, vocabulary, maximum, padded;
};
struct OAIOnnxRun {
    OAIOnnxSession *owner;
    OrtRunOptions *options;
    OrtMemoryInfo *memory;
    OrtValue *values[3];
    OrtValue *output;
    int64_t *buffers[3];
    float *result;
    int32_t sequence;
    int executed;
};

static int32_t status(const OrtApi *api, OrtStatus *value) {
    if (!value) return OAI_ORT_OK;
    enum OrtErrorCode code = api->GetErrorCode(value);
    api->ReleaseStatus(value);
    return code == ORT_INVALID_ARGUMENT || code == ORT_INVALID_GRAPH || code == ORT_INVALID_PROTOBUF
        ? OAI_ORT_INVALID : OAI_ORT_UNAVAILABLE;
}

void OAIOnnxDeleteRun(OAIOnnxRun *run) {
    if (!run) return;
    const OrtApi *api = run->owner->api;
    if (run->output) api->ReleaseValue(run->output);
    for (size_t i = 0; i < 3; ++i) {
        if (run->values[i]) api->ReleaseValue(run->values[i]);
        free(run->buffers[i]);
    }
    if (run->memory) api->ReleaseMemoryInfo(run->memory);
    if (run->options) api->ReleaseRunOptions(run->options);
    free(run->result);
    free(run);
}

void OAIOnnxDeleteSession(OAIOnnxSession *owner) {
    if (!owner) return;
    if (owner->session) owner->api->ReleaseSession(owner->session);
    if (owner->environment) owner->api->ReleaseEnv(owner->environment);
    for (size_t i = 0; i < 3; ++i) free(owner->names[i]);
    free(owner->output_name);
    free(owner);
}

static int valid_shape(OAIOnnxSession *owner, const OrtTypeInfo *type, int output) {
    const OrtTensorTypeAndShapeInfo *tensor = NULL;
    ONNXTensorElementDataType element;
    size_t rank = 0;
    int64_t dims[3] = {0};
    if (status(owner->api, owner->api->CastTypeInfoToTensorInfo(type, &tensor)) || !tensor) return 0;
    if (status(owner->api, owner->api->GetTensorElementType(tensor, &element))) return 0;
    if (status(owner->api, owner->api->GetDimensionsCount(tensor, &rank))) return 0;
    if (rank != (output ? 3U : 2U) || element != (output ? ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT : ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64)) return 0;
    if (status(owner->api, owner->api->GetDimensions(tensor, dims, rank))) return 0;
    if (dims[0] != 1 && dims[0] != -1) return 0;
    if (dims[1] != -1 && !(owner->padded && dims[1] == owner->maximum)) return 0;
    return !output || dims[2] == owner->dimensions;
}

static int validate(OAIOnnxSession *owner) {
    const OrtApi *api = owner->api;
    size_t count = 0;
    OrtAllocator *allocator = NULL;
    if (status(api, api->GetAllocatorWithDefaultOptions(&allocator))) return 0;
    if (status(api, api->SessionGetOverridableInitializerCount(owner->session, &count)) || count) return 0;
    if (status(api, api->SessionGetInputCount(owner->session, &count)) || count != owner->inputs) return 0;
    unsigned matched = 0;
    for (size_t i = 0; i < count; ++i) {
        char *name = NULL;
        OrtTypeInfo *type = NULL;
        if (status(api, api->SessionGetInputName(owner->session, i, allocator, &name))) return 0;
        unsigned found = 0;
        for (size_t n = 0; n < owner->inputs; ++n) if (!strcmp(name, owner->names[n])) found = 1U << n;
        if (status(api, api->AllocatorFree(allocator, name))) return 0;
        if (!found || (matched & found)) return 0;
        matched |= found;
        if (status(api, api->SessionGetInputTypeInfo(owner->session, i, &type))) return 0;
        int valid = valid_shape(owner, type, 0);
        api->ReleaseTypeInfo(type);
        if (!valid) return 0;
    }
    if (status(api, api->SessionGetOutputCount(owner->session, &count))) return 0;
    for (size_t i = 0; i < count; ++i) {
        char *name = NULL;
        OrtTypeInfo *type = NULL;
        if (status(api, api->SessionGetOutputName(owner->session, i, allocator, &name))) return 0;
        int selected = !strcmp(name, owner->output_name);
        if (status(api, api->AllocatorFree(allocator, name))) return 0;
        if (!selected) continue;
        if (status(api, api->SessionGetOutputTypeInfo(owner->session, i, &type))) return 0;
        int valid = valid_shape(owner, type, 1);
        api->ReleaseTypeInfo(type);
        return valid;
    }
    return 0;
}

int32_t OAIOnnxLoad(const char *path, const char *runtime_version, int32_t dimensions,
                    int32_t vocabulary_size, int32_t maximum_tokens, int32_t padded,
                    int32_t threads, const char *ids_name, const char *mask_name,
                    const char *types_name, const char *output_name, OAIOnnxSession **out) {
    if (!out) return OAI_ORT_INVALID;
    *out = NULL;
    if (!path || !runtime_version || !ids_name || !mask_name || !output_name || dimensions < 1 || dimensions > 4096 ||
        vocabulary_size < 1 || vocabulary_size > 65536 || maximum_tokens < 2 || maximum_tokens > 512 || threads < 1 || threads > 4) return OAI_ORT_INVALID;
    const OrtApiBase *base = OrtGetApiBase();
    if (!base || strcmp(base->GetVersionString(), runtime_version)) return OAI_ORT_UNAVAILABLE;
    const OrtApi *api = base->GetApi(ORT_API_VERSION);
    if (!api) return OAI_ORT_UNAVAILABLE;
    OAIOnnxSession *owner = calloc(1, sizeof(*owner));
    if (!owner) return OAI_ORT_UNAVAILABLE;
    owner->api = api; owner->dimensions = dimensions; owner->vocabulary = vocabulary_size;
    owner->maximum = maximum_tokens; owner->padded = padded; owner->inputs = types_name ? 3 : 2;
    owner->names[0] = strdup(ids_name); owner->names[1] = strdup(mask_name);
    owner->names[2] = types_name ? strdup(types_name) : NULL;
    owner->output_name = strdup(output_name);
    OrtSessionOptions *options = NULL;
    int32_t result = OAI_ORT_UNAVAILABLE;
    if (!owner->names[0] || !owner->names[1] || (types_name && !owner->names[2]) || !owner->output_name) goto end;
#define CHECK(call) do { result = status(api, (call)); if (result) goto end; } while (0)
    CHECK(api->CreateEnv(ORT_LOGGING_LEVEL_FATAL, "ondevice-ai-embeddings", &owner->environment));
    CHECK(api->DisableTelemetryEvents(owner->environment));
    CHECK(api->CreateSessionOptions(&options));
    CHECK(api->SetSessionExecutionMode(options, ORT_SEQUENTIAL));
    CHECK(api->SetIntraOpNumThreads(options, threads));
    CHECK(api->SetInterOpNumThreads(options, 1));
    CHECK(api->SetSessionLogSeverityLevel(options, ORT_LOGGING_LEVEL_FATAL));
    CHECK(api->CreateSession(owner->environment, path, options, &owner->session));
    result = validate(owner) ? OAI_ORT_OK : OAI_ORT_INVALID;
end:
    if (options) api->ReleaseSessionOptions(options);
    if (result) OAIOnnxDeleteSession(owner); else *out = owner;
    return result;
#undef CHECK
}

int32_t OAIOnnxPrepare(OAIOnnxSession *owner, const int64_t *ids, const int64_t *mask,
                       const int64_t *types, int32_t sequence, OAIOnnxRun **out) {
    if (!out) return OAI_ORT_INVALID;
    *out = NULL;
    if (!owner || !ids || !mask || !types || sequence < 2 || sequence > owner->maximum ||
        (owner->padded && sequence != owner->maximum)) return OAI_ORT_INVALID;
    int active = 0, padding = 0;
    for (int32_t i = 0; i < sequence; ++i) {
        if (ids[i] < 0 || ids[i] >= owner->vocabulary || types[i] != 0 || (mask[i] != 0 && mask[i] != 1)) return OAI_ORT_INVALID;
        if (!mask[i]) padding = 1;
        else { if (padding) return OAI_ORT_INVALID; active++; }
    }
    if (active < 2) return OAI_ORT_INVALID;
    OAIOnnxRun *run = calloc(1, sizeof(*run));
    if (!run) return OAI_ORT_UNAVAILABLE;
    run->owner = owner; run->sequence = sequence;
    const OrtApi *api = owner->api;
    int32_t result;
    int64_t input_shape[2] = {1, sequence};
    int64_t output_shape[3] = {1, sequence, owner->dimensions};
    const int64_t *sources[3] = {ids, mask, types};
#define CHECK(call) do { result = status(api, (call)); if (result) goto end; } while (0)
    CHECK(api->CreateRunOptions(&run->options));
    CHECK(api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &run->memory));
    for (size_t i = 0; i < owner->inputs; ++i) {
        run->buffers[i] = malloc((size_t)sequence * sizeof(int64_t));
        if (!run->buffers[i]) { result = OAI_ORT_UNAVAILABLE; goto end; }
        memcpy(run->buffers[i], sources[i], (size_t)sequence * sizeof(int64_t));
        CHECK(api->CreateTensorWithDataAsOrtValue(run->memory, run->buffers[i], (size_t)sequence * sizeof(int64_t), input_shape, 2,
                                               ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &run->values[i]));
    }
    size_t elements = (size_t)sequence * (size_t)owner->dimensions;
    run->result = calloc(elements, sizeof(float));
    if (!run->result) { result = OAI_ORT_UNAVAILABLE; goto end; }
    CHECK(api->CreateTensorWithDataAsOrtValue(run->memory, run->result, elements * sizeof(float), output_shape, 3,
                                           ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &run->output));
    result = OAI_ORT_OK;
end:
    if (result) OAIOnnxDeleteRun(run); else *out = run;
    return result;
#undef CHECK
}

int32_t OAIOnnxExecute(OAIOnnxRun *run) {
    if (!run || run->executed) return OAI_ORT_INVALID;
    OAIOnnxSession *owner = run->owner;
    OrtValue *output[1] = {run->output};
    const char *names[1] = {owner->output_name};
    int32_t result = status(owner->api, owner->api->Run(owner->session, run->options,
        (const char *const *)owner->names, (const OrtValue *const *)run->values, owner->inputs, names, 1, output));
    if (output[0] != run->output) {
        if (output[0]) owner->api->ReleaseValue(output[0]);
        return OAI_ORT_PROTOCOL;
    }
    if (!result) run->executed = 1;
    return result;
}
int32_t OAIOnnxCancel(OAIOnnxRun *run) {
    return run ? status(run->owner->api, run->owner->api->RunOptionsSetTerminate(run->options)) : OAI_ORT_INVALID;
}
const float *OAIOnnxOutput(OAIOnnxRun *run) { return run && run->executed ? run->result : NULL; }
