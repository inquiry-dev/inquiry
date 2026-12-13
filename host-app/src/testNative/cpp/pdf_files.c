#include <inquiry.h>

#include <stdio.h>
#include <string.h>

#ifdef _WIN32
#include <windows.h>
#include <io.h>
#define fileno _fileno
#define fdopen _fdopen
#define close_fd _close
#define seek_fd _lseek
#define read_fd _read
#else
#include <stdatomic.h>
#include <unistd.h>
#define close_fd close
#define seek_fd lseek
#define read_fd read
#endif

static void inspect(inquiry_call call, const char *arguments, void *data) {
    (void)data;
    char id[INQUIRY_FILE_ID_CAPACITY];
    if (sscanf(arguments, "{\"id\":\"%36[0-9a-f-]\"}", id) != 1) {
        inquiry_tool_fail(call, "Missing File ID");
        return;
    }
    const int first = inquiry_file_open_read(call, id);
    const int second = inquiry_file_open_read(call, id);
    FILE *a = first >= 0 ? fdopen(first, "rb") : NULL;
    FILE *b = second >= 0 ? fdopen(second, "rb") : NULL;
    if (!a && first >= 0) close_fd(first);
    if (!b && second >= 0) close_fd(second);

    int ok = a && b && first != second && inquiry_file_release(call, id);
    int stale = inquiry_file_open_read(call, id);
    if (stale >= 0) close_fd(stale);
    ok = ok && stale < 0;

    char encoded[16384];
    size_t size = 0;
    if (ok) {
        // Both open descriptors remain readable after release and start at offset zero.
        const char digits[] = "0123456789abcdef";
        int ch;
        while ((ch = fgetc(a)) != EOF && size < sizeof(encoded) - 3) {
            if (ch != fgetc(b)) {
                ok = 0;
                break;
            }
            encoded[1 + size++] = digits[ch >> 4];
            encoded[1 + size++] = digits[ch & 15];
        }
        ok = ok && ch == EOF && fgetc(b) == EOF && !ferror(a) && !ferror(b);
    }
    if (a) fclose(a);
    if (b) fclose(b);
    if (!ok) {
        inquiry_tool_fail(call, "Descriptor ownership check failed");
        return;
    }
    encoded[0] = '"';
    encoded[1 + size] = '"';
    encoded[2 + size] = '\0';
    inquiry_tool_complete(call, encoded);
}

static void pend(inquiry_call call, const char *arguments, void *data) {
    (void)arguments;
#ifdef _WIN32
    InterlockedExchange64(data, call);
#else
    atomic_store((_Atomic inquiry_call *)data, call);
#endif
}

#ifdef _WIN32
static volatile LONG64 pending_call;
#else
static _Atomic inquiry_call pending_call;
#endif

extern JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_host_PdfFileProbe_register(
    JNIEnv *env, jobject self, jobject registry) {
    (void)self;
    const inquiry_tool inspect_tool = {
        "inspect_pdf", "Read and release the PDF", "{\"type\":\"object\"}",
        NULL, NULL, 0, 0, inspect, NULL,
    };
    const inquiry_tool pending_tool = {
        "pending_import", "Hold a native call for a descriptor", "{\"type\":\"object\"}",
        NULL, NULL, 0, 0, pend, (void *)&pending_call,
    };
    return inquiry_tool_register(env, registry, &inspect_tool) &&
        inquiry_tool_register(env, registry, &pending_tool);
}

extern JNIEXPORT jlong JNICALL Java_io_github_inquirydev_host_PdfFileProbe_pending(
    JNIEnv *env, jobject self) {
    (void)env;
    (void)self;
#ifdef _WIN32
    return InterlockedCompareExchange64(&pending_call, 0, 0);
#else
    return atomic_load(&pending_call);
#endif
}

extern JNIEXPORT jstring JNICALL Java_io_github_inquirydev_host_PdfFileProbe_importFile(
    JNIEnv *env, jobject self, jlong call, jstring path, jint mode) {
    (void)self;
    const char *name = (*env)->GetStringUTFChars(env, path, NULL);
    if (!name) return NULL;
    FILE *source = fopen(name, "rb");
    (*env)->ReleaseStringUTFChars(env, path, name);
    if (!source) return NULL;
    // Start at the second byte and prove the caller can still read and close the source.
    const int source_fd = fileno(source);
    if (seek_fd(source_fd, 1, SEEK_SET) != 1) {
        fclose(source);
        return NULL;
    }
    char id[INQUIRY_FILE_ID_CAPACITY] = "unmodified";
    const int fd = mode == 1 ? -1 : source_fd;
    const int imported = inquiry_file_import_fd(call, fd, "native.txt", mode == 2 ? "invalid" : "text/plain", id);
    char first = 0;
    const int still_open = seek_fd(source_fd, 0, SEEK_SET) == 0 && read_fd(source_fd, &first, 1) == 1 && first == 'p';
    fclose(source);
    return still_open && (imported || id[0] == '\0') ? (*env)->NewStringUTF(env, id) : NULL;
}

extern JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_host_PdfFileProbe_finish(
    JNIEnv *env, jobject self, jlong call, jboolean success) {
    (void)env;
    (void)self;
    if (success) return inquiry_tool_complete(call, "\"ok\"");
    return inquiry_tool_fail(call, "Probe failed");
}
