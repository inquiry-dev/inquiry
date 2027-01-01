#include <inquiry.h>

/* A strict C consumer, also compiled when linking the Android Prefab package. */
inquiry_tasks task_consumer_open(JNIEnv *env, jobject adapter) {
    return inquiry_tasks_open(env, adapter);
}

inquiry_task_operation task_consumer_submit(inquiry_tasks tasks, const char *request,
                                             const inquiry_task_listener *listener) {
    return inquiry_task_submit(tasks, request, listener);
}
