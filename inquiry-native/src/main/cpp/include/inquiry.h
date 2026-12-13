#ifndef INQUIRY_H
#define INQUIRY_H

#include <jni.h>
#include <stdint.h>

#if defined(_WIN32)
#if defined(INQUIRY_EXPORTS)
#define INQUIRY_API __declspec(dllexport)
#else
#define INQUIRY_API __declspec(dllimport)
#endif
#else
#define INQUIRY_API __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

/* A process-local value. Copy it to worker threads as needed; zero is invalid. */
typedef int64_t inquiry_call;

/* Strings are NUL-terminated UTF-8. Callback arguments are borrowed for that callback. */
typedef void (*inquiry_tool_callback)(inquiry_call call, const char *arguments_json, void *user_data);
typedef void (*inquiry_message_sink)(void *output, const char *message);
typedef void (*inquiry_approval_callback)(const char *arguments_json, inquiry_message_sink write_message,
                                          void *output, void *user_data);
typedef void (*inquiry_host_ui_callback)(JNIEnv *env, jobject activity, void *user_data);
typedef void (*inquiry_release_callback)(void *user_data);

enum {
    INQUIRY_APPROVAL_ONCE = 0,
    INQUIRY_APPROVAL_TASK = 1,
    INQUIRY_APPROVAL_ALWAYS = 2,
};

typedef struct inquiry_tool {
    const char *name;
    const char *description;
    const char *schema_json;
    /* Set at most one approval source. With neither, the tool runs without approval. */
    const char *approval_message;
    inquiry_approval_callback approval_callback;
    int32_t approval_maximum;
    /* Zero uses the default of 60 seconds. */
    int64_t timeout_millis;
    inquiry_tool_callback invoke;
    void *user_data;
} inquiry_tool;

/* Pass the NativeHostTools object supplied by the Kotlin host and its current JNIEnv.
 * Returns 1 on success. The descriptor and strings are copied. Keep callbacks and
 * user_data valid for the registration and any already dispatched callbacks. */
INQUIRY_API int inquiry_tool_register(JNIEnv *env, jobject registry, const inquiry_tool *tool);

/* Removes a tool from the shared registry. Already running tools can still complete. */
INQUIRY_API int inquiry_tool_remove(JNIEnv *env, jobject registry, const char *name);

/* Return 1 if the report was accepted. The first report wins. NULL completes with no value.
 * The failure reason must be safe to disclose to the model. Callable on any thread. */
INQUIRY_API int inquiry_tool_complete(inquiry_call call, const char *result_json);
INQUIRY_API int inquiry_tool_fail(inquiry_call call, const char *public_reason);

/* Returns 1 when the call can no longer accept work, including after cancellation or completion. */
INQUIRY_API int inquiry_call_is_cancelled(inquiry_call call);

#define INQUIRY_FILE_ID_CAPACITY 37

/* File operations use the active call's Conversation and can block. Use a worker
 * thread. Import copies from the fd's current position to EOF. The caller owns
 * the source fd and must keep it open and avoid concurrent reads until return.
 * On success (1), out_id receives the NUL-terminated ID. On failure (0), it is
 * empty. Report a successful tool result to retain the import. */
INQUIRY_API int inquiry_file_import_fd(inquiry_call call, int source_fd, const char *name,
                                      const char *mime_type, char out_id[INQUIRY_FILE_ID_CAPACITY]);

/* Returns a fresh read-only fd positioned at the start, or -1 on failure.
 * The caller closes it. Only sequential reads are guaranteed. */
INQUIRY_API int inquiry_file_open_read(inquiry_call call, const char *id);

/* Returns 1 on release. Subsequent opens of this ID fail. */
INQUIRY_API int inquiry_file_release(inquiry_call call, const char *id);

/* Queues a main-thread callback. In the background the Task waits for a resumed Host Activity.
 * Both JNI arguments are callback-scoped. Return promptly and make no blocking calls.
 * If accepted (1), release runs exactly once after the callback or if the request is discarded.
 * release is optional and may run on any thread. If rejected (0), the caller owns cleanup. */
INQUIRY_API int inquiry_call_with_host_ui(inquiry_call call, inquiry_host_ui_callback callback,
                                          void *user_data, inquiry_release_callback release);

#ifdef __cplusplus
}
#endif

#endif
