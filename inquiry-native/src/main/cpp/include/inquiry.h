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

enum {
    INQUIRY_PICK_FILE_COMPLETED = 0,
    INQUIRY_PICK_FILE_CANCELLED = 1,
    INQUIRY_PICK_FILE_FAILED = 2,
};

/* file_id is borrowed for this callback and is NULL unless status is COMPLETED. */
typedef void (*inquiry_pick_file_callback)(inquiry_call call, int32_t status,
                                          const char *file_id, void *user_data);

/* Queue one SDK-managed picker. The request returns without waiting for the user.
 * Only one pick may be outstanding per call. The callback runs on an SDK worker
 * and can use the File ID with inquiry_file_open_read. Complete the tool successfully
 * to retain the file. User cancellation delivers CANCELLED and leaves the call active.
 * If the call ends first, the picker may be discarded without a callback.
 * For an accepted request (1), optional release runs exactly once after callback
 * or discard. Keep user_data valid until release. For rejection (0), the caller
 * owns cleanup. Callbacks may start before the requesting function returns. */
INQUIRY_API int inquiry_call_pick_file(inquiry_call call, const char *mime_type,
                                      inquiry_pick_file_callback callback, void *user_data,
                                      inquiry_release_callback release);

/* Queues a main-thread callback. In the background the Task waits for a resumed Host Activity.
 * Both JNI arguments are callback-scoped. Return promptly and make no blocking calls.
 * If accepted (1), release runs exactly once after the callback or if the request is discarded.
 * release is optional and may run on any thread. If rejected (0), the caller owns cleanup. */
INQUIRY_API int inquiry_call_with_host_ui(inquiry_call call, inquiry_host_ui_callback callback,
                                          void *user_data, inquiry_release_callback release);

/* Task control handles are process-local, copyable values. Zero is invalid. */
typedef int64_t inquiry_tasks;
typedef int64_t inquiry_task_operation;

/* json is NUL-terminated UTF-8 borrowed only until the callback returns.
 * Callbacks run off the calling thread, may begin before the initiating call
 * returns, and must return promptly. Calls can be made from a callback.
 * Each operation has its own callback sequence. Different sequences may overlap. */
typedef void (*inquiry_task_callback)(inquiry_task_operation operation, const char *json, void *user_data);

typedef struct inquiry_task_listener {
    inquiry_task_callback receive;
    void *user_data;
    inquiry_release_callback release;
} inquiry_task_listener;

/* Bind the NativeTasks adapter supplied by Kotlin. The returned handle may be
 * used from any thread without JNIEnv. Close it when no longer needed. */
INQUIRY_API inquiry_tasks inquiry_tasks_open(JNIEnv *env, jobject adapter);
/* Stops all observations on this handle. Accepted commands and Tasks continue.
 * Idempotent. Pending observation releases may run after this call returns. */
INQUIRY_API void inquiry_tasks_close(inquiry_tasks tasks);

/* The following functions copy their UTF-8 inputs and listener descriptor.
 * A nonzero operation ID transfers cleanup to the bridge. Optional release
 * runs exactly once after the last callback, on any thread. On zero the
 * caller still owns its data. Commands send one structured reply. */
INQUIRY_API inquiry_task_operation inquiry_task_submit(inquiry_tasks tasks, const char *request_json,
                                                       const inquiry_task_listener *listener);
INQUIRY_API inquiry_task_operation inquiry_task_follow_up(inquiry_tasks tasks, const char *previous_task_id,
                                                          const char *request_json, const inquiry_task_listener *listener);
/* Delivers a snapshot and subsequent events, ending after a terminal event,
 * when no live stream exists, on an error, or when stopped. */
INQUIRY_API inquiry_task_operation inquiry_task_observe(inquiry_tasks tasks, const char *task_id,
                                                        const inquiry_task_listener *listener);
/* Returns 1 if this call stopped the observation. A callback already in
 * flight may finish. Use release as the lifetime fence. The Task continues. */
INQUIRY_API int inquiry_task_unsubscribe(inquiry_task_operation observation);
INQUIRY_API inquiry_task_operation inquiry_task_record(inquiry_tasks tasks, const char *task_id,
                                                       const inquiry_task_listener *listener);
/* Waits asynchronously for a live Task's terminal result. */
INQUIRY_API inquiry_task_operation inquiry_task_result(inquiry_tasks tasks, const char *task_id,
                                                       const inquiry_task_listener *listener);
INQUIRY_API inquiry_task_operation inquiry_task_cancel(inquiry_tasks tasks, const char *task_id,
                                                       const inquiry_task_listener *listener);
INQUIRY_API inquiry_task_operation inquiry_task_answer(inquiry_tasks tasks, const char *task_id,
                                                       const char *question_id, const char *answer,
                                                       const inquiry_task_listener *listener);
/* For Host Tool Approval only. decision_json is {"kind":"reject"} or
 * {"kind":"allow","scope":"Once"} (scope can also be Task or Always). */
INQUIRY_API inquiry_task_operation inquiry_task_respond_to_approval(inquiry_tasks tasks, const char *task_id,
                                                                    const char *request_id, const char *decision_json,
                                                                    const inquiry_task_listener *listener);

#ifdef __cplusplus
}
#endif

#endif
