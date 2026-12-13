#include "inquiry.h"
#include "inquiry_jni.h"

#include <stdlib.h>
#include <string.h>

static JavaVM *vm;
static jclass bridge;
static jmethodID register_tool;
static jmethodID remove_tool;
static jmethodID report_tool;
static jmethodID is_cancelled;
static jmethodID request_ui;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *java_vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*java_vm)->GetEnv(java_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;

    jclass type = (*env)->FindClass(env, "io/github/inquirydev/nativebridge/NativeBridge");
    if (!type) return JNI_ERR;
    register_tool = (*env)->GetStaticMethodID(env, type, "register", "(Ljava/lang/Object;[B[B[B[BIJJJJ)Z");
    if (!register_tool) return JNI_ERR;
    remove_tool = (*env)->GetStaticMethodID(env, type, "remove", "(Ljava/lang/Object;[B)Z");
    if (!remove_tool) return JNI_ERR;
    report_tool = (*env)->GetStaticMethodID(env, type, "report", "(JZ[B)Z");
    if (!report_tool) return JNI_ERR;
    is_cancelled = (*env)->GetStaticMethodID(env, type, "isCancelled", "(J)Z");
    if (!is_cancelled) return JNI_ERR;
    request_ui = (*env)->GetStaticMethodID(env, type, "requestUi", "(JJJJ)Z");
    if (!request_ui) return JNI_ERR;
    if (!inquiry_task_jni_init(env)) return JNI_ERR;
    bridge = (*env)->NewGlobalRef(env, type);
    if (!bridge) return JNI_ERR;
    vm = java_vm;
    return JNI_VERSION_1_6;
}

jbyteArray inquiry_utf8_bytes(JNIEnv *env, const char *text) {
    if (!text) return NULL;
    size_t length = strlen(text);
    if (length > INT32_MAX) return NULL;
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)length);
    if (!bytes) return NULL;
    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)length, (const jbyte *)text);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->DeleteLocalRef(env, bytes);
        return NULL;
    }
    return bytes;
}

char *inquiry_copy_bytes(JNIEnv *env, jbyteArray bytes) {
    jsize length = (*env)->GetArrayLength(env, bytes);
    char *text = malloc((size_t)length + 1);
    if (!text) return NULL;
    (*env)->GetByteArrayRegion(env, bytes, 0, length, (jbyte *)text);
    if ((*env)->ExceptionCheck(env)) {
        free(text);
        return NULL;
    }
    text[length] = '\0';
    return text;
}

static jboolean finish(JNIEnv *env, jboolean value) {
    if (!(*env)->ExceptionCheck(env)) return value;
    (*env)->ExceptionClear(env);
    return JNI_FALSE;
}

int inquiry_tool_register(JNIEnv *env, jobject registry, const inquiry_tool *tool) {
    if (!bridge || !env || !registry || !tool || !tool->invoke || !tool->name ||
        !tool->description || !tool->schema_json || (tool->approval_message && tool->approval_callback) ||
        (*env)->ExceptionCheck(env)) return 0;
    if ((*env)->PushLocalFrame(env, 4) != JNI_OK) return finish(env, JNI_FALSE);

    jboolean ok = JNI_FALSE;
    jbyteArray name = inquiry_utf8_bytes(env, tool->name);
    jbyteArray description = name ? inquiry_utf8_bytes(env, tool->description) : NULL;
    jbyteArray schema = description ? inquiry_utf8_bytes(env, tool->schema_json) : NULL;
    jbyteArray message = schema ? inquiry_utf8_bytes(env, tool->approval_message) : NULL;
    if (schema && (message || !tool->approval_message) && !(*env)->ExceptionCheck(env)) {
        ok = (*env)->CallStaticBooleanMethod(env, bridge, register_tool, registry, name, description,
            schema, message, (jint)tool->approval_maximum, (jlong)tool->timeout_millis,
            (jlong)(intptr_t)tool->invoke, (jlong)(intptr_t)tool->approval_callback,
            (jlong)(intptr_t)tool->user_data);
    }
    ok = finish(env, ok);
    (*env)->PopLocalFrame(env, NULL);
    return ok;
}

int inquiry_tool_remove(JNIEnv *env, jobject registry, const char *name) {
    if (!bridge || !env || !registry || !name || (*env)->ExceptionCheck(env)) return 0;
    jbyteArray bytes = inquiry_utf8_bytes(env, name);
    jboolean ok = JNI_FALSE;
    if (bytes && !(*env)->ExceptionCheck(env)) {
        ok = (*env)->CallStaticBooleanMethod(env, bridge, remove_tool, registry, bytes);
    }
    ok = finish(env, ok);
    (*env)->DeleteLocalRef(env, bytes);
    return ok;
}

JNIEnv *inquiry_worker_env(int *attached) {
    JNIEnv *env = NULL;
    if (!vm) return NULL;
    jint status = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
    if (status == JNI_OK) return env;
    if (status != JNI_EDETACHED || (*vm)->AttachCurrentThread(vm, (void **)&env, NULL) != JNI_OK) return NULL;
    *attached = 1;
    return env;
}

void inquiry_detach_worker(int attached) {
    if (attached) (*vm)->DetachCurrentThread(vm);
}

static int report(inquiry_call call, jboolean success, const char *text) {
    int attached = 0;
    JNIEnv *env = inquiry_worker_env(&attached);
    if (!env || (*env)->ExceptionCheck(env)) return 0;
    jbyteArray bytes = inquiry_utf8_bytes(env, text);
    jboolean ok = JNI_FALSE;
    if ((bytes || !text) && !(*env)->ExceptionCheck(env)) {
        ok = (*env)->CallStaticBooleanMethod(env, bridge, report_tool, (jlong)call, success, bytes);
    }
    ok = finish(env, ok);
    (*env)->DeleteLocalRef(env, bytes);
    inquiry_detach_worker(attached);
    return ok;
}

int inquiry_tool_complete(inquiry_call call, const char *result_json) {
    return report(call, JNI_TRUE, result_json);
}

int inquiry_tool_fail(inquiry_call call, const char *public_reason) {
    return public_reason ? report(call, JNI_FALSE, public_reason) : 0;
}

int inquiry_call_is_cancelled(inquiry_call call) {
    int attached = 0;
    JNIEnv *env = inquiry_worker_env(&attached);
    if (!env || (*env)->ExceptionCheck(env)) return 1;
    jboolean cancelled = (*env)->CallStaticBooleanMethod(env, bridge, is_cancelled, (jlong)call);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        cancelled = JNI_TRUE;
    }
    inquiry_detach_worker(attached);
    return cancelled;
}

int inquiry_call_with_host_ui(inquiry_call call, inquiry_host_ui_callback callback,
                              void *user_data, inquiry_release_callback release) {
    if (!callback) return 0;
    int attached = 0;
    JNIEnv *env = inquiry_worker_env(&attached);
    if (!env || (*env)->ExceptionCheck(env)) return 0;
    jboolean ok = (*env)->CallStaticBooleanMethod(env, bridge, request_ui, (jlong)call,
        (jlong)(intptr_t)callback, (jlong)(intptr_t)user_data, (jlong)(intptr_t)release);
    ok = finish(env, ok);
    inquiry_detach_worker(attached);
    return ok;
}

JNIEXPORT void JNICALL Java_io_github_inquirydev_nativebridge_NativeBridge_invokeTool(
    JNIEnv *env, jclass type, jlong callback, jlong data, jlong call, jbyteArray arguments) {
    (void)type;
    char *text = inquiry_copy_bytes(env, arguments);
    if (text) {
        ((inquiry_tool_callback)(intptr_t)callback)((inquiry_call)call, text, (void *)(intptr_t)data);
        free(text);
    } else if (!(*env)->ExceptionCheck(env)) {
        inquiry_tool_fail(call, "Unable to read native tool arguments");
    }
}

struct approval_output {
    JNIEnv *env;
    jbyteArray message;
};

static void write_message(void *output, const char *message) {
    struct approval_output *result = output;
    if (!result->message && !(*result->env)->ExceptionCheck(result->env)) {
        result->message = inquiry_utf8_bytes(result->env, message);
    }
}

JNIEXPORT jbyteArray JNICALL Java_io_github_inquirydev_nativebridge_NativeBridge_approvalMessage(
    JNIEnv *env, jclass type, jlong callback, jlong data, jbyteArray arguments) {
    (void)type;
    struct approval_output output = {env, NULL};
    char *text = inquiry_copy_bytes(env, arguments);
    if (text) {
        ((inquiry_approval_callback)(intptr_t)callback)(text, write_message, &output, (void *)(intptr_t)data);
        free(text);
    }
    return output.message;
}

JNIEXPORT void JNICALL Java_io_github_inquirydev_nativebridge_NativeBridge_showUi(
    JNIEnv *env, jclass type, jlong callback, jlong data, jobject activity) {
    (void)type;
    ((inquiry_host_ui_callback)(intptr_t)callback)(env, activity, (void *)(intptr_t)data);
}

JNIEXPORT void JNICALL Java_io_github_inquirydev_nativebridge_NativeBridge_releaseUi(
    JNIEnv *env, jclass type, jlong release, jlong data) {
    (void)env;
    (void)type;
    ((inquiry_release_callback)(intptr_t)release)((void *)(intptr_t)data);
}
