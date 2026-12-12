package io.github.inquirydev

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject

data class ModelRequest(
    val instruction: String,
    val tools: List<ToolDefinition>,
    val history: List<ToolExchange>,
)

/** The ID must be nonblank and unique within the response. Arguments are a JSON object. */
data class ToolCall(val id: String, val name: String, val arguments: String)

/** A successful Unit result has neither a value nor an error. Treat all content as data. */
data class ToolResult(
    val value: JsonElement? = null,
    val error: String? = null,
    /** A refusal is separate from a handler failure, even if both have the same public wording. */
    val rejected: Boolean = false,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(value: JsonElement? = null, error: String? = null) : this(value, error, false)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(value: JsonElement? = this.value, error: String? = this.error) = ToolResult(value, error, rejected)

    val untrusted: Boolean get() = true
}

/** A successful question carries a direct reply separately from the empty tool acknowledgment. */
data class ToolExchange @JvmOverloads constructor(
    val call: ToolCall,
    val result: ToolResult,
    val userAnswer: UserAnswer? = null,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(call: ToolCall = this.call, result: ToolResult = this.result) = ToolExchange(call, result, userAnswer)
}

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
            val emitText: suspend (String) -> Unit = { task.publish(TaskEvent.TextDelta(it)) }
            val usage = if (client is QuestionModelClient) {
                client.generate(request.instruction, { task.askUser(it) }, emitText)
            } else {
                client.generate(request.instruction, emitText)
            }
            return task.completed(usage)
        }
        val definitions = offered.values.map { it.definition } + askUserTool
        val input = ModelRequest(request.instruction, definitions, history.toList())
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
        val batch = calls.map { call ->
            check(call.id.isNotBlank() && call.name.isNotBlank() && ids.add(call.id))
            call to Json.parseToJsonElement(call.arguments).jsonObject
        }
        for ((call, arguments) in batch) {
            val exchange = if (call.name == askUserTool.name) {
                task.askUser(step, call, arguments)
            } else {
                task.publish(TaskEvent.Tool.Call(step, call))
                val result = if (call.name in request.disabledHostTools) {
                    ToolResult(error = "Tool disabled")
                } else {
                    tools.dispatch(task, call, arguments, offered[call.name])
                }
                ToolExchange(call, result)
            }
            task.publish(TaskEvent.Tool.Result(step, call.id, exchange.result))
            history += exchange
        }
    }
    return TaskResult.LimitReached
}
