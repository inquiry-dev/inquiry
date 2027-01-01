#ifndef INQUIRY_JNI_H
#define INQUIRY_JNI_H

#include <jni.h>

int inquiry_task_jni_init(JNIEnv *env);
JNIEnv *inquiry_worker_env(int *attached);
void inquiry_detach_worker(int attached);
jbyteArray inquiry_utf8_bytes(JNIEnv *env, const char *text);
char *inquiry_copy_bytes(JNIEnv *env, jbyteArray bytes);

#endif
