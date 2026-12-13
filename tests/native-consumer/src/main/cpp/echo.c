#include <inquiry.h>
#include <string.h>

static void echo(inquiry_call call, const char *arguments, void *data) {
    (void)data;
    if (strcmp(arguments, "{\"text\":\"新🙂\"}") == 0) {
        inquiry_tool_complete(call, arguments);
    } else {
        inquiry_tool_fail(call, "Invalid text");
    }
}

int register_echo(JNIEnv *env, jobject registry) {
    const inquiry_tool tool = {
        .name = "native_echo",
        .description = "Echo a string",
        .schema_json = "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}",
        .approval_message = "Allow the native echo?",
        .invoke = echo,
    };
    return inquiry_tool_register(env, registry, &tool);
}
