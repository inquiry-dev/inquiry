#include "inquiry.h"
#include "inquiry_jni.h"

#include <stdlib.h>

enum task_command {
    SUBMIT, FOLLOW_UP, OBSERVE, RECORD, RESULT, CANCEL, ANSWER, RESPOND_TO_APPROVAL
};

static jclass bridge;
static jmethodID open_tasks;
static jmethodID close_tasks;
static jmethodID launch_task;
static jmethodID stop_observation;

int inquiry_task_jni_init(JNIEnv *env) {
    jclass type = (*env)->FindClass(env, "io/github/inquirydev/nativebridge/NativeTaskBridge");
    if (!type) return 0;
    open_tasks = (*env)->GetStaticMethodID(env, type, "open", "(Ljava/lang/Object;)J");
    if (!open_tasks) return 0;
    close_tasks = (*env)->GetStaticMethodID(env, type, "close", "(J)V");
    if (!close_tasks) return 0;
    launch_task = (*env)->GetStaticMethodID(env, type, "launch", "(JI[B[B[BJJJ)J");
    if (!launch_task) return 0;
    stop_observation = (*env)->GetStaticMethodID(env, type, "unsubscribe", "(J)Z");
    if (!stop_observation) return 0;
    bridge = (*env)->NewGlobalRef(env, type);
    return bridge != NULL;
}

static jlong clear_failure(JNIEnv *env, jlong value) {
    if (!(*env)->ExceptionCheck(env)) return value;
    (*env)->ExceptionClear(env);
    return 0;
}

inquiry_tasks inquiry_tasks_open(JNIEnv *env, jobject adapter) {
    if (!bridge || !env || !adapter || (*env)->ExceptionCheck(env)) return 0;
    jlong tasks = (*env)->CallStaticLongMethod(env, bridge, open_tasks, adapter);
    return clear_failure(env, tasks);
}

void inquiry_tasks_close(inquiry_tasks tasks) {
    int attached = 0;
    JNIEnv *env = inquiry_worker_env(&attached);
    if (env && !(*env)->ExceptionCheck(env)) {
        (*env)->CallStaticVoidMethod(env, bridge, close_tasks, (jlong)tasks);
        clear_failure(env, 0);
    }
    inquiry_detach_worker(attached);
}

static inquiry_task_operation launch(inquiry_tasks tasks, enum task_command command, const char *task_id,
                                      const char *request_id, const char *payload,
                                      const inquiry_task_listener *listener) {
    if (!tasks || !listener || !listener->receive ||
        (command != SUBMIT && !task_id) ||
        ((command == ANSWER || command == RESPOND_TO_APPROVAL) && !request_id) ||
        ((command == SUBMIT || command == FOLLOW_UP || command == ANSWER ||
          command == RESPOND_TO_APPROVAL) && !payload)) return 0;

    int attached = 0;
    JNIEnv *env = inquiry_worker_env(&attached);
    jlong operation = 0;
    if (env && !(*env)->ExceptionCheck(env)) {
        if ((*env)->PushLocalFrame(env, 3) == JNI_OK) {
            jbyteArray task = inquiry_utf8_bytes(env, task_id);
            jbyteArray request = (task || !task_id) ? inquiry_utf8_bytes(env, request_id) : NULL;
            jbyteArray input = (request || !request_id) && (task || !task_id)
                ? inquiry_utf8_bytes(env, payload) : NULL;
            if ((task || !task_id) && (request || !request_id) && (input || !payload)) {
                operation = (*env)->CallStaticLongMethod(env, bridge, launch_task, (jlong)tasks, (jint)command,
                    task, request, input, (jlong)(intptr_t)listener->receive,
                    (jlong)(intptr_t)listener->user_data, (jlong)(intptr_t)listener->release);
            }
            operation = clear_failure(env, operation);
            (*env)->PopLocalFrame(env, NULL);
        } else {
            clear_failure(env, 0);
        }
    }
    inquiry_detach_worker(attached);
    return operation;
}

inquiry_task_operation inquiry_task_submit(inquiry_tasks tasks, const char *request_json,
                                           const inquiry_task_listener *listener) {
    return launch(tasks, SUBMIT, NULL, NULL, request_json, listener);
}

inquiry_task_operation inquiry_task_follow_up(inquiry_tasks tasks, const char *previous_task_id,
                                              const char *request_json, const inquiry_task_listener *listener) {
    return launch(tasks, FOLLOW_UP, previous_task_id, NULL, request_json, listener);
}

inquiry_task_operation inquiry_task_observe(inquiry_tasks tasks, const char *task_id,
                                            const inquiry_task_listener *listener) {
    return launch(tasks, OBSERVE, task_id, NULL, NULL, listener);
}

int inquiry_task_unsubscribe(inquiry_task_operation observation) {
    int attached = 0;
    JNIEnv *env = inquiry_worker_env(&attached);
    jboolean stopped = JNI_FALSE;
    if (env && !(*env)->ExceptionCheck(env)) {
        stopped = (*env)->CallStaticBooleanMethod(env, bridge, stop_observation, (jlong)observation);
        stopped = (jboolean)clear_failure(env, stopped);
    }
    inquiry_detach_worker(attached);
    return stopped;
}

inquiry_task_operation inquiry_task_record(inquiry_tasks tasks, const char *task_id,
                                           const inquiry_task_listener *listener) {
    return launch(tasks, RECORD, task_id, NULL, NULL, listener);
}

inquiry_task_operation inquiry_task_result(inquiry_tasks tasks, const char *task_id,
                                           const inquiry_task_listener *listener) {
    return launch(tasks, RESULT, task_id, NULL, NULL, listener);
}

inquiry_task_operation inquiry_task_cancel(inquiry_tasks tasks, const char *task_id,
                                           const inquiry_task_listener *listener) {
    return launch(tasks, CANCEL, task_id, NULL, NULL, listener);
}

inquiry_task_operation inquiry_task_answer(inquiry_tasks tasks, const char *task_id, const char *question_id,
                                           const char *answer, const inquiry_task_listener *listener) {
    return launch(tasks, ANSWER, task_id, question_id, answer, listener);
}

inquiry_task_operation inquiry_task_respond_to_approval(inquiry_tasks tasks, const char *task_id,
                                                        const char *request_id, const char *decision_json,
                                                        const inquiry_task_listener *listener) {
    return launch(tasks, RESPOND_TO_APPROVAL, task_id, request_id, decision_json, listener);
}

JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativebridge_NativeTaskBridge_deliver(
    JNIEnv *env, jclass type, jlong callback, jlong data, jlong operation, jbyteArray json) {
    (void)type;
    char *text = inquiry_copy_bytes(env, json);
    if (!text) return (jboolean)clear_failure(env, JNI_FALSE);
    ((inquiry_task_callback)(intptr_t)callback)((inquiry_task_operation)operation, text, (void *)(intptr_t)data);
    free(text);
    return (jboolean)clear_failure(env, JNI_TRUE);
}

JNIEXPORT void JNICALL Java_io_github_inquirydev_nativebridge_NativeTaskBridge_release(
    JNIEnv *env, jclass type, jlong callback, jlong data) {
    (void)type;
    ((inquiry_release_callback)(intptr_t)callback)((void *)(intptr_t)data);
    clear_failure(env, 0);
}
