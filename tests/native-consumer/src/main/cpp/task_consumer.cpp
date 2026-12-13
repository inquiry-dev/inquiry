#include <inquiry.h>

#include <atomic>
#include <cstdio>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#ifdef _WIN32
#define fileno _fileno
#endif

extern "C" inquiry_tasks task_consumer_open(JNIEnv *, jobject);
extern "C" inquiry_task_operation task_consumer_submit(inquiry_tasks, const char *, const inquiry_task_listener *);

namespace {
struct Inbox {
    std::mutex lock;
    std::deque<std::string> messages;
    bool stop_in_callback = false;
    bool stopped = false;
    int releases = 0;
};

using Owner = std::shared_ptr<Inbox>;
std::atomic<int> tool_calls;
std::mutex import_lock;
std::string source_path;
std::string imported_file;
inquiry_call pending_import;

struct Operation {
    Owner inbox;
    inquiry_task_operation id;
};

void receive(inquiry_task_operation id, const char *json, void *data) {
    auto &inbox = **static_cast<Owner *>(data);
    std::lock_guard guard(inbox.lock);
    inbox.messages.emplace_back(json);
    if (inbox.stop_in_callback) inbox.stopped = inquiry_task_unsubscribe(id) == 1;
}

void release(void *data) {
    std::unique_ptr<Owner> owner(static_cast<Owner *>(data));
    std::lock_guard guard((*owner)->lock);
    ++(*owner)->releases;
}

std::string bytes(JNIEnv *env, jbyteArray data) {
    if (!data) return {};
    std::string text(env->GetArrayLength(data), '\0');
    env->GetByteArrayRegion(data, 0, static_cast<jsize>(text.size()), reinterpret_cast<jbyte *>(text.data()));
    return text;
}

void count_tool(inquiry_call call, const char *, void *) {
    ++tool_calls;
    inquiry_tool_complete(call, "{\"fromNative\":true}");
}

void import_tool(inquiry_call call, const char *, void *) {
    std::lock_guard guard(import_lock);
    auto *source = std::fopen(source_path.c_str(), "rb");
    if (!source) {
        inquiry_tool_fail(call, "Could not open fixture");
        return;
    }
    char id[INQUIRY_FILE_ID_CAPACITY];
    const bool imported = inquiry_file_import_fd(call, fileno(source), "native.txt", "text/plain", id);
    const bool still_open = std::fseek(source, 0, SEEK_SET) == 0 && std::fgetc(source) == 'n';
    std::fclose(source);
    if (!imported || !still_open) {
        inquiry_tool_fail(call, "Could not import fixture or source descriptor was closed");
        return;
    }
    imported_file = id;
    pending_import = call;
}
}

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_registerTool(
    JNIEnv *env, jobject, jobject registry) {
    const inquiry_tool tool = {
        "native_count", "Count invocations", "{\"type\":\"object\"}", "Allow a count?",
        nullptr, INQUIRY_APPROVAL_ONCE, 0, count_tool, nullptr,
    };
    return inquiry_tool_register(env, registry, &tool);
}

extern "C" JNIEXPORT jint JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_toolCalls(JNIEnv *, jobject) {
    return tool_calls.load();
}

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_registerImport(
    JNIEnv *env, jobject, jobject registry, jbyteArray path) {
    {
        std::lock_guard guard(import_lock);
        source_path = bytes(env, path);
        if (env->ExceptionCheck()) return false;
        imported_file.clear();
        pending_import = 0;
    }
    const inquiry_tool tool = {
        "native_import", "Import a file", "{\"type\":\"object\"}", nullptr,
        nullptr, INQUIRY_APPROVAL_ONCE, 0, import_tool, nullptr,
    };
    return inquiry_tool_register(env, registry, &tool);
}

extern "C" JNIEXPORT jstring JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_importedFile(
    JNIEnv *env, jobject) {
    std::lock_guard guard(import_lock);
    return imported_file.empty() ? nullptr : env->NewStringUTF(imported_file.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_finishImport(
    JNIEnv *, jobject) {
    std::lock_guard guard(import_lock);
    return inquiry_tool_complete(pending_import, "\"ok\"");
}

extern "C" JNIEXPORT jlong JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_open(
    JNIEnv *env, jobject, jobject adapter) {
    return task_consumer_open(env, adapter);
}

extern "C" JNIEXPORT void JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_close(
    JNIEnv *, jobject, jlong session) {
    inquiry_tasks_close(session);
}

extern "C" JNIEXPORT jlong JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_launch(
    JNIEnv *env, jobject, jlong session, jint command, jbyteArray task, jbyteArray request,
    jbyteArray input, jboolean stop_in_callback) {
    const auto id = bytes(env, task);
    if (env->ExceptionCheck()) return 0;
    const auto request_id = bytes(env, request);
    if (env->ExceptionCheck()) return 0;
    const auto payload = bytes(env, input);
    if (env->ExceptionCheck()) return 0;

    auto inbox = std::make_shared<Inbox>();
    inbox->stop_in_callback = stop_in_callback;
    auto *data = new Owner(inbox);
    const inquiry_task_listener listener = {receive, data, release};
    inquiry_task_operation operation = 0;
    std::thread([&] {
        switch (command) {
            case 0: operation = task_consumer_submit(session, payload.c_str(), &listener); break;
            case 1: operation = inquiry_task_follow_up(session, id.c_str(), payload.c_str(), &listener); break;
            case 2: operation = inquiry_task_observe(session, id.c_str(), &listener); break;
            case 3: operation = inquiry_task_record(session, id.c_str(), &listener); break;
            case 4: operation = inquiry_task_result(session, id.c_str(), &listener); break;
            case 5: operation = inquiry_task_cancel(session, id.c_str(), &listener); break;
            case 6: operation = inquiry_task_answer(session, id.c_str(), request_id.c_str(), payload.c_str(), &listener); break;
            case 7:
                operation = inquiry_task_respond_to_approval(session, id.c_str(), request_id.c_str(), payload.c_str(), &listener);
                break;
        }
    }).join();
    if (!operation) {
        delete data;
        return 0;
    }
    return reinterpret_cast<jlong>(new Operation{std::move(inbox), operation});
}

extern "C" JNIEXPORT jbyteArray JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_take(
    JNIEnv *env, jobject, jlong handle) {
    auto &inbox = *reinterpret_cast<Operation *>(handle)->inbox;
    std::lock_guard guard(inbox.lock);
    if (inbox.messages.empty()) return nullptr;
    const auto &json = inbox.messages.front();
    auto result = env->NewByteArray(static_cast<jsize>(json.size()));
    if (!result) return nullptr;
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(json.size()), reinterpret_cast<const jbyte *>(json.data()));
    inbox.messages.pop_front();
    return result;
}

extern "C" JNIEXPORT jint JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_releases(
    JNIEnv *, jobject, jlong handle) {
    auto &inbox = *reinterpret_cast<Operation *>(handle)->inbox;
    std::lock_guard guard(inbox.lock);
    return inbox.releases;
}

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_stoppedInCallback(
    JNIEnv *, jobject, jlong handle) {
    auto &inbox = *reinterpret_cast<Operation *>(handle)->inbox;
    std::lock_guard guard(inbox.lock);
    return inbox.stopped;
}

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_stop(
    JNIEnv *, jobject, jlong handle) {
    return inquiry_task_unsubscribe(reinterpret_cast<Operation *>(handle)->id);
}

extern "C" JNIEXPORT void JNICALL Java_io_github_inquirydev_nativefixture_TaskConsumer_dispose(
    JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Operation *>(handle);
}
