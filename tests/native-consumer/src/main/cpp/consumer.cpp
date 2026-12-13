#include <inquiry.h>

#include <atomic>
#include <cstring>
#include <new>
#include <thread>

extern "C" int register_echo(JNIEnv *env, jobject registry);

namespace {
std::atomic<inquiry_call> worker_call;
std::atomic<int> worker_report;
std::atomic<int> ui_callbacks;
std::atomic<int> ui_releases;

void approval(const char *arguments, inquiry_message_sink write, void *output, void *) {
    if (std::strcmp(arguments, "{\"text\":\"prepare\"}") == 0) {
        const char message[] = "Allow native worker to prepare?";
        write(output, message);
    }
}

void worker(inquiry_call call, const char *arguments, void *) {
    if (std::strcmp(arguments, "{\"text\":\"prepare\"}") != 0) {
        inquiry_tool_fail(call, "Invalid worker arguments");
        return;
    }
    worker_call.store(call);
}

struct UiRequest {
    inquiry_call call;
    bool rendered = false;
};

void show_ui(JNIEnv *env, jobject activity, void *data) {
    auto &request = *static_cast<UiRequest *>(data);
    ++ui_callbacks;
    jclass type = env->GetObjectClass(activity);
    jmethodID probe = type ? env->GetMethodID(type, "probeNativeUi", "()Z") : nullptr;
    if (probe) request.rendered = env->CallBooleanMethod(activity, probe) == JNI_TRUE;
}

void unexpected_ui(JNIEnv *, jobject, void *) {
    ++ui_callbacks;
}

void release_ui(void *data) {
    auto *request = static_cast<UiRequest *>(data);
    if (request->rendered) inquiry_tool_complete(request->call, "\"Activity callback returned\"");
    ++ui_releases;
    delete request;
}

void ui(inquiry_call call, const char *, void *) {
    auto *request = new (std::nothrow) UiRequest{call};
    if (!request || !inquiry_call_with_host_ui(call, show_ui, request, release_ui)) {
        delete request;
        inquiry_tool_fail(call, "Could not request UI");
    }
}
}

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativefixture_Consumer_registerTools(
    JNIEnv *env, jobject, jobject registry) {
    const inquiry_tool worker_tool = {
        "native_worker", "Run a native worker", "{\"type\":\"object\"}",
        nullptr, approval, INQUIRY_APPROVAL_TASK, 0, worker, nullptr,
    };
    const inquiry_tool ui_tool = {
        "native_ui", "Use the current screen", "{\"type\":\"object\"}",
        nullptr, nullptr, INQUIRY_APPROVAL_ONCE, 750, ui, nullptr,
    };
    return register_echo(env, registry) && inquiry_tool_register(env, registry, &worker_tool) &&
        inquiry_tool_register(env, registry, &ui_tool);
}

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativefixture_Consumer_removeEcho(
    JNIEnv *env, jobject, jobject registry) {
    return inquiry_tool_remove(env, registry, "native_echo");
}

extern "C" JNIEXPORT jlong JNICALL Java_io_github_inquirydev_nativefixture_Consumer_pendingWorker(JNIEnv *, jobject) {
    return worker_call.load();
}

extern "C" JNIEXPORT void JNICALL Java_io_github_inquirydev_nativefixture_Consumer_reportFromWorker(
    JNIEnv *, jobject, jboolean fail) {
    worker_report.store(0);
    const auto call = worker_call.load();
    std::thread([call, fail] {
        const int cancelled = inquiry_call_is_cancelled(call);
        const int accepted = fail ? inquiry_tool_fail(call, "Worker failed") :
            inquiry_tool_complete(call, "{\"worker\":true}");
        const int duplicate = inquiry_tool_complete(call, "\"duplicate\"");
        const int late_ui = inquiry_call_with_host_ui(call, unexpected_ui, nullptr, nullptr);
        worker_report.store(1 + cancelled * 2 + accepted * 4 + duplicate * 8 + late_ui * 16);
    }).detach();
}

extern "C" JNIEXPORT jint JNICALL Java_io_github_inquirydev_nativefixture_Consumer_workerReport(JNIEnv *, jobject) {
    return worker_report.load();
}

extern "C" JNIEXPORT jint JNICALL Java_io_github_inquirydev_nativefixture_Consumer_uiCallbacks(JNIEnv *, jobject) {
    return ui_callbacks.load();
}

extern "C" JNIEXPORT jint JNICALL Java_io_github_inquirydev_nativefixture_Consumer_uiReleases(JNIEnv *, jobject) {
    return ui_releases.load();
}
