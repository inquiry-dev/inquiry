#include <inquiry.h>
#include <atomic>
#include <string>

#ifdef _WIN32
#include <io.h>
#define read_fd _read
#define close_fd _close
#else
#include <unistd.h>
#define read_fd read
#define close_fd close
#endif

static std::atomic<inquiry_call> queued{0};
static std::atomic<int> callbacks{0};
static std::atomic<int> releases{0};

static void release(void *data) {
    delete static_cast<inquiry_call *>(data);
    ++releases;
}

static void picked(inquiry_call call, int32_t status, const char *id, void *data) {
    ++callbacks;
    if (*static_cast<inquiry_call *>(data) != call) {
        inquiry_tool_fail(call, "Incorrect callback data");
    } else if (status == INQUIRY_PICK_FILE_CANCELLED && id == nullptr) {
        inquiry_tool_complete(call, "\"cancelled\"");
    } else if (status == INQUIRY_PICK_FILE_FAILED && id == nullptr) {
        inquiry_tool_complete(call, "\"failed\"");
    } else if (status == INQUIRY_PICK_FILE_COMPLETED && id != nullptr) {
        int fd = inquiry_file_open_read(call, id);
        if (fd < 0) {
            inquiry_tool_fail(call, "Cannot open selected File ID");
            return;
        }
        std::string bytes;
        char buffer[64];
        int count;
        while ((count = read_fd(fd, buffer, sizeof(buffer))) > 0) {
            bytes.append(buffer, count);
        }
        const int closed = close_fd(fd);
        if (count != 0 || closed != 0) {
            inquiry_tool_fail(call, "Cannot read and close selected file");
            return;
        }
        std::string hex;
        const char digits[] = "0123456789abcdef";
        for (unsigned char byte : bytes) {
            hex += digits[byte >> 4];
            hex += digits[byte & 15];
        }
        const std::string report = std::string("{\"id\":\"") + id + "\",\"bytes\":\"" + hex + "\"}";
        inquiry_tool_complete(call, report.c_str());
    } else {
        inquiry_tool_fail(call, "Unexpected picker result");
    }
}

static void pick(inquiry_call call, const char *arguments, void *data) {
    (void)arguments;
    (void)data;
    auto *owned = new inquiry_call(call);
    if (!inquiry_call_pick_file(call, "application/pdf", picked, owned, release)) {
        delete owned;
        inquiry_tool_fail(call, "Picker request was not accepted");
    } else {
        queued = call;
    }
}

extern "C" JNIEXPORT jlong JNICALL Java_io_github_inquirydev_nativefixture_PickerProbe_queued(
    JNIEnv *, jobject) { return queued; }

extern "C" JNIEXPORT jint JNICALL Java_io_github_inquirydev_nativefixture_PickerProbe_callbacks(
    JNIEnv *, jobject) { return callbacks; }

extern "C" JNIEXPORT jint JNICALL Java_io_github_inquirydev_nativefixture_PickerProbe_releases(
    JNIEnv *, jobject) { return releases; }

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativefixture_PickerProbe_report(
    JNIEnv *, jobject, jlong call) { return inquiry_tool_complete(call, "\"continued\""); }

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativefixture_PickerProbe_requestAgain(
    JNIEnv *, jobject, jlong call) {
    auto *owned = new inquiry_call(call);
    if (inquiry_call_pick_file(call, "application/pdf", picked, owned, release)) return JNI_TRUE;
    delete owned;
    return JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativefixture_PickerProbe_register(
    JNIEnv *env, jobject, jobject registry) {
    const inquiry_tool tool = {
        "native_pick_pdf", "Pick one PDF", "{\"type\":\"object\"}",
        nullptr, nullptr, 0, 1500, pick, nullptr,
    };
    return inquiry_tool_register(env, registry, &tool);
}
