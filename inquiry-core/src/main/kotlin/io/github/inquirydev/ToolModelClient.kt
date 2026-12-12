package io.github.inquirydev

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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
    val rejected: Boolean,
) {
    @JvmOverloads
    constructor(value: JsonElement? = null, error: String? = null) : this(value, error, false)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(value: JsonElement? = this.value, error: String? = this.error) = ToolResult(value, error, rejected)

    val untrusted: Boolean get() = true
}

data class ToolExchange(val call: ToolCall, val result: ToolResult)

sealed interface ModelOutput {
    data class Text(val text: String) : ModelOutput
    data class Call(val call: ToolCall) : ModelOutput
}

fun interface ToolModelClient : ModelClient {
    /** Emit deltas and complete calls in order. Signal retryable truncation with [PartialModelResponseException]. */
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
    var lastFailure: Pair<String, JsonObject>? = null
    var failures = 0
    var total = TokenUsage(0, 0)
    val limits = request.limits
    var retries = 0
    for (step in 1..limits.maxSteps) {
        currentCoroutineContext().ensureActive()
        task.publish(TaskEvent.Step(step))
        val offered = tools.snapshot(request.disabledHostTools)
        val calls = mutableListOf<ToolCall>()
        val usage = try {
            if (client is ToolModelClient) {
                val input = ModelRequest(request.instruction, offered.values.map { it.definition }, history.toList())
                client.generate(input) { output ->
                    when (output) {
                        is ModelOutput.Text -> task.publish(TaskEvent.TextDelta(output.text))
                        is ModelOutput.Call -> calls += output.call
                    }
                }
            } else {
                check(offered.isEmpty()) { "Model Client does not support Host Tools" }
                client.generate(request.instruction) { task.publish(TaskEvent.TextDelta(it)) }
            }
        } catch (partial: PartialModelResponseException) {
            currentCoroutineContext().ensureActive()
            task.discardPartialText()
            if (step == limits.maxSteps) return TaskResult.LimitReached
            if (retries == 3) throw partial
            delay(100L shl retries)
            retries++
            continue
        }
        currentCoroutineContext().ensureActive()
        retries = 0
        check(usage.inputTokens >= 0 && usage.outputTokens >= 0)
        if (step == limits.maxSteps) return TaskResult.LimitReached
        limits.maxTokens?.let { limit ->
            // Subtract from the remaining budget so even an oversized report cannot wrap the sum.
            val remaining = limit - total.inputTokens - total.outputTokens
            if (usage.inputTokens >= remaining || usage.outputTokens >= remaining - usage.inputTokens) {
                return TaskResult.LimitReached
            }
        }
        total = TokenUsage(
            Math.addExact(total.inputTokens, usage.inputTokens),
            Math.addExact(total.outputTokens, usage.outputTokens),
        )
        if (calls.isEmpty()) return task.completed(total)
        // Check the whole batch before a handler can produce side effects.
        val ids = mutableSetOf<String>()
        val batch = calls.map { call ->
            check(call.id.isNotBlank() && call.name.isNotBlank() && ids.add(call.id))
            call to Json.parseToJsonElement(call.arguments).jsonObject
        }
        for ((call, arguments) in batch) {
            currentCoroutineContext().ensureActive()
            task.publish(TaskEvent.Tool.Call(step, call))
            val result = if (call.name in request.disabledHostTools) {
                ToolResult(error = "Tool disabled")
            } else {
                tools.execute(call.name, arguments, offered[call.name])
            }
            currentCoroutineContext().ensureActive()
            task.publish(TaskEvent.Tool.Result(step, call.id, result))
            history += ToolExchange(call, result)
            val failure = if (result.error == null || result.rejected) null else call.name to arguments
            failures = when {
                failure == null -> 0
                failure == lastFailure -> failures + 1
                else -> 1
            }
            lastFailure = failure
            if (failures == 3) return TaskResult.LimitReached
        }
    }
    return TaskResult.LimitReached
}
