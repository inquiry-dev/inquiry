#include "inquiry.h"
#include "inquiry_jni.h"

#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#include <io.h>
#include <wchar.h>
#else
#include <poll.h>
#include <unistd.h>
#define _read read
#define _write write
#define _close close
#endif

static JavaVM *vm;
static jclass bridge;
static jmethodID register_tool;
static jmethodID remove_tool;
static jmethodID report_tool;
static jmethodID is_cancelled;
static jmethodID request_ui;
static jmethodID import_file;
static jmethodID open_file;
static jmethodID release_file;
static jmethodID request_pick_file;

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
    import_file = (*env)->GetStaticMethodID(env, type, "importFile", "(JI[B[B[B)Z");
    if (!import_file) return JNI_ERR;
    open_file = (*env)->GetStaticMethodID(env, type, "openFile", "(J[B)I");
    if (!open_file) return JNI_ERR;
    release_file = (*env)->GetStaticMethodID(env, type, "releaseFile", "(J[B)Z");
    if (!release_file) return JNI_ERR;
    request_pick_file = (*env)->GetStaticMethodID(env, type, "requestPickFile", "(J[BJJJ)Z");
    if (!request_pick_file) return JNI_ERR;
    bridge = (*env)->NewGlobalRef(env, type);
    if (!bridge) return JNI_ERR;
    if (!inquiry_task_jni_init(env)) {
        (*env)->DeleteGlobalRef(env, bridge);
        bridge = NULL;
        return JNI_ERR;
    }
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
    if (status != JNI_EDETACHED) return NULL;
#ifdef __ANDROID__
    if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return NULL;
#else
    if ((*vm)->AttachCurrentThread(vm, (void **)&env, NULL) != JNI_OK) return NULL;
#endif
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

int inquiry_file_import_fd(inquiry_call call, int source_fd, const char *name,
                           const char *mime_type, char out_id[INQUIRY_FILE_ID_CAPACITY]) {
    if (!out_id) return 0;
    out_id[0] = '\0';
    if (source_fd < 0 || !name || !mime_type) return 0;
    int attached = 0;
    JNIEnv *env = inquiry_worker_env(&attached);
    if (!env || (*env)->ExceptionCheck(env)) return 0;
    jboolean ok = JNI_FALSE;
    if ((*env)->PushLocalFrame(env, 3) == JNI_OK) {
        jbyteArray display = inquiry_utf8_bytes(env, name);
        jbyteArray type = display ? inquiry_utf8_bytes(env, mime_type) : NULL;
        jbyteArray id = type ? (*env)->NewByteArray(env, INQUIRY_FILE_ID_CAPACITY - 1) : NULL;
        if (id && !(*env)->ExceptionCheck(env)) {
            ok = (*env)->CallStaticBooleanMethod(env, bridge, import_file, (jlong)call,
                (jint)source_fd, display, type, id);
            if (ok && !(*env)->ExceptionCheck(env)) {
                (*env)->GetByteArrayRegion(env, id, 0, INQUIRY_FILE_ID_CAPACITY - 1, (jbyte *)out_id);
                out_id[INQUIRY_FILE_ID_CAPACITY - 1] = '\0';
            }
        }
        (*env)->PopLocalFrame(env, NULL);
    }
    ok = finish(env, ok);
    if (!ok) out_id[0] = '\0';
    if (attached) (*vm)->DetachCurrentThread(vm);
    return ok;
}

static int file_lookup(inquiry_call call, const char *id, int release) {
    const int failure = release ? 0 : -1;
    if (!id || strlen(id) != INQUIRY_FILE_ID_CAPACITY - 1) return failure;
    int attached = 0;
    JNIEnv *env = inquiry_worker_env(&attached);
    if (!env || (*env)->ExceptionCheck(env)) return failure;
    jbyteArray bytes = inquiry_utf8_bytes(env, id);
    int result = failure;
    if (bytes && !(*env)->ExceptionCheck(env)) {
        if (release) {
            result = (*env)->CallStaticBooleanMethod(env, bridge, release_file, (jlong)call, bytes);
        } else {
            result = (*env)->CallStaticIntMethod(env, bridge, open_file, (jlong)call, bytes);
        }
    }
    if (!finish(env, JNI_TRUE)) result = failure;
    (*env)->DeleteLocalRef(env, bytes);
    if (attached) (*vm)->DetachCurrentThread(vm);
    return result;
}

int inquiry_file_open_read(inquiry_call call, const char *id) {
    return file_lookup(call, id, 0);
}

int inquiry_file_release(inquiry_call call, const char *id) {
    return file_lookup(call, id, 1);
}

int inquiry_call_pick_file(inquiry_call call, const char *mime_type,
                           inquiry_pick_file_callback callback, void *user_data,
                           inquiry_release_callback release) {
    if (!mime_type || !callback) return 0;
    int attached = 0;
    JNIEnv *env = inquiry_worker_env(&attached);
    if (!env || (*env)->ExceptionCheck(env)) return 0;
    jbyteArray mime = inquiry_utf8_bytes(env, mime_type);
    jboolean ok = JNI_FALSE;
    if (mime && !(*env)->ExceptionCheck(env)) {
        ok = (*env)->CallStaticBooleanMethod(env, bridge, request_pick_file, (jlong)call, mime,
            (jlong)(intptr_t)callback, (jlong)(intptr_t)user_data, (jlong)(intptr_t)release);
    }
    ok = finish(env, ok);
    (*env)->DeleteLocalRef(env, mime);
    inquiry_detach_worker(attached);
    return ok;
}

JNIEXPORT void JNICALL Java_io_github_inquirydev_nativebridge_NativeBridge_deliverPick(
    JNIEnv *env, jclass type, jlong callback, jlong data, jlong call, jint status, jbyteArray file_id) {
    (void)type;
    char id[INQUIRY_FILE_ID_CAPACITY];
    const char *result = NULL;
    if (file_id && (*env)->GetArrayLength(env, file_id) == INQUIRY_FILE_ID_CAPACITY - 1) {
        (*env)->GetByteArrayRegion(env, file_id, 0, INQUIRY_FILE_ID_CAPACITY - 1, (jbyte *)id);
        if (!finish(env, JNI_TRUE)) status = INQUIRY_PICK_FILE_FAILED;
        else {
            id[INQUIRY_FILE_ID_CAPACITY - 1] = '\0';
            result = id;
        }
    }
    if (status == INQUIRY_PICK_FILE_COMPLETED && !result) status = INQUIRY_PICK_FILE_FAILED;
    ((inquiry_pick_file_callback)(intptr_t)callback)(call, status, result, (void *)(intptr_t)data);
}

#ifdef _WIN32
static void ignore_crt_parameter(const wchar_t *expression, const wchar_t *function,
                                 const wchar_t *file, unsigned int line, uintptr_t reserved) {
    (void)expression;
    (void)function;
    (void)file;
    (void)line;
    (void)reserved;
}
#endif

JNIEXPORT jint JNICALL Java_io_github_inquirydev_nativebridge_NativeBridge_readFd(
    JNIEnv *env, jclass type, jint fd, jbyteArray destination) {
    (void)type;
    jbyte buffer[16 * 1024];
    jsize capacity = (*env)->GetArrayLength(env, destination);
    if (capacity > sizeof(buffer)) capacity = sizeof(buffer);
#ifdef _WIN32
    _invalid_parameter_handler previous = _set_thread_local_invalid_parameter_handler(ignore_crt_parameter);
    int count = _read(fd, buffer, capacity);
    _set_thread_local_invalid_parameter_handler(previous);
#else
    struct pollfd source = {fd, POLLIN, 0};
    int ready = poll(&source, 1, 50);
    if (ready == 0 || (ready < 0 && errno == EINTR)) return -2;
    if (ready < 0) return -1;
    int count = read(fd, buffer, capacity);
    if (count < 0 && (errno == EINTR || errno == EAGAIN)) return -2;
#endif
    if (count > 0) (*env)->SetByteArrayRegion(env, destination, 0, count, buffer);
    return count;
}

JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativebridge_NativeBridge_writeFd(
    JNIEnv *env, jclass type, jint fd, jbyteArray source, jint count) {
    (void)type;
    jbyte buffer[16 * 1024];
    if (count < 0 || count > sizeof(buffer)) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, source, 0, count, buffer);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
    for (int offset = 0; offset < count;) {
        int written = _write(fd, buffer + offset, count - offset);
        if (written < 0 && errno == EINTR) continue;
        if (written <= 0) return JNI_FALSE;
        offset += written;
    }
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL Java_io_github_inquirydev_nativebridge_NativeBridge_openSpool(
    JNIEnv *env, jclass type, jstring path, jboolean writable) {
    (void)type;
#ifdef _WIN32
    const jchar *name = (*env)->GetStringChars(env, path, NULL);
    if (!name) return -1;
    int length = (*env)->GetStringLength(env, path);
    wchar_t *terminated = malloc(((size_t)length + 1) * sizeof(wchar_t));
    int fd = -1;
    if (terminated) {
        memcpy(terminated, name, length * sizeof(wchar_t));
        terminated[length] = L'\0';
        int flags = writable ? _O_WRONLY : (_O_RDONLY | _O_TEMPORARY);
        fd = _wopen(terminated, flags | _O_BINARY | _O_NOINHERIT);
        free(terminated);
    }
    (*env)->ReleaseStringChars(env, path, name);
#else
    const char *name = (*env)->GetStringUTFChars(env, path, NULL);
    if (!name) return -1;
    int fd = open(name, O_CLOEXEC | O_NOFOLLOW | (writable ? O_WRONLY : O_RDONLY));
    (*env)->ReleaseStringUTFChars(env, path, name);
#endif
    return fd;
}

JNIEXPORT void JNICALL Java_io_github_inquirydev_nativebridge_NativeBridge_closeFd(
    JNIEnv *env, jclass type, jint fd) {
    (void)env;
    (void)type;
    _close(fd);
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

JNIEXPORT void JNICALL Java_io_github_inquirydev_nativebridge_NativeBridge_releaseData(
    JNIEnv *env, jclass type, jlong release, jlong data) {
    (void)env;
    (void)type;
    ((inquiry_release_callback)(intptr_t)release)((void *)(intptr_t)data);
}
