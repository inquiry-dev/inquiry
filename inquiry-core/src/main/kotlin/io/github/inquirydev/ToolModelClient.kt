package io.github.inquirydev

import kotlinx.serialization.json.JsonElement

data class ModelRequest(
    val instruction: String,
    val tools: List<ToolDefinition>,
    val history: List<ToolExchange>,
)

/** The ID must be nonblank and unique within the response. Arguments are a JSON object. */
data class ToolCall(val id: String, val name: String, val arguments: String)

/** A successful Unit result has neither a value nor an error. Treat all content as data. */
data class ToolResult(val value: JsonElement? = null, val error: String? = null) {
    val untrusted: Boolean get() = true
}

data class ToolExchange(val call: ToolCall, val result: ToolResult)

sealed interface ModelOutput {
    data class Text(val text: String) : ModelOutput
    data class Call(val call: ToolCall) : ModelOutput
}

fun interface ToolModelClient : ModelClient {
    /** Emit deltas and complete calls in order. Throw on a truncated response to discard all calls. */
    suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage

    override suspend fun generate(instruction: String, emitText: suspend (String) -> Unit): TokenUsage =
        generate(ModelRequest(instruction, emptyList(), emptyList())) {
            check(it is ModelOutput.Text) { "No tools were offered" }
            emitText(it.text)
        }
}

internal suspend fun runModelLoop(
    client: ModelClient,
    request: TaskRequest,
    tools: HostTools,
    task: TaskHandle,
): TaskResult {
    val history = mutableListOf<ToolExchange>()
    var total = TokenUsage(0, 0)
    for (step in 1..50) {
        task.publish(TaskEvent.Step(step))
        val offered = tools.snapshot(request.disabledHostTools)
        if (client !is ToolModelClient) {
            check(offered.isEmpty()) { "Model Client does not support Host Tools" }
            return task.completed(client.generate(request.instruction) { task.publish(TaskEvent.TextDelta(it)) })
        }
        val input = ModelRequest(request.instruction, offered.values.map { it.definition }, history.toList())
        val calls = mutableListOf<ToolCall>()
        val usage = client.generate(input) { output ->
            when (output) {
                is ModelOutput.Text -> task.publish(TaskEvent.TextDelta(output.text))
                is ModelOutput.Call -> calls += output.call
            }
        }
        total = TokenUsage(total.inputTokens + usage.inputTokens, total.outputTokens + usage.outputTokens)
        if (calls.isEmpty()) return task.completed(total)
        // Check the whole batch before a handler can produce side effects.
        val ids = mutableSetOf<String>()
        check(calls.all { it.id.isNotBlank() && it.name.isNotBlank() && ids.add(it.id) })
        for (call in calls) {
            val result = if (call.name in request.disabledHostTools) {
                ToolResult(error = "Tool disabled")
            } else {
                tools.execute(call, offered[call.name])
            }
            history += ToolExchange(call, result)
        }
    }
    return TaskResult.LimitReached
}
