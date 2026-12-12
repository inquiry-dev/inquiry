package io.github.inquirydev

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

data class ModelRequest @JvmOverloads constructor(
    val instruction: String,
    val tools: List<ToolDefinition>,
    val history: List<ToolExchange>,
    val images: List<ModelImage> = emptyList(),
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        instruction: String = this.instruction,
        tools: List<ToolDefinition> = this.tools,
        history: List<ToolExchange> = this.history,
    ) = ModelRequest(instruction, tools, history, images)
}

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
    val contextWindowTokens: Int get() = Int.MAX_VALUE
    val supportsImages: Boolean get() = false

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
        task.trace.model(step, request.modelClientId, retries + 1)
        val offered = tools.snapshot(request.disabledHostTools)
        val calls = mutableListOf<ToolCall>()
        val usage = try {
            if (client is ToolModelClient) {
                val definitions = offered.values.map { it.definition } + askUserTool
                val input = ModelRequest(request.instruction, definitions, history.toList())
                client.generate(input) { output ->
                    when (output) {
                        is ModelOutput.Text -> task.publish(TaskEvent.TextDelta(output.text))
                        is ModelOutput.Call -> calls += output.call
                    }
                }
            } else {
                check(offered.isEmpty()) { "Model Client does not support Host Tools" }
                val emitText: suspend (String) -> Unit = { task.publish(TaskEvent.TextDelta(it)) }
                if (client is QuestionModelClient) {
                    client.generate(request.instruction, { task.askUser(it) }, emitText)
                } else {
                    client.generate(request.instruction, emitText)
                }
            }
        } catch (partial: PartialModelResponseException) {
            currentCoroutineContext().ensureActive()
            task.trace.partial(step < limits.maxSteps && retries < 3)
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
        task.trace.modelFinished(usage)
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
            call to call.parseArguments()
        }
        for ((call, arguments) in batch) {
            currentCoroutineContext().ensureActive()
            val name = if (call.name == askUserTool.name) askUserTool.name else offered[call.name]?.definition?.name
            task.trace.tool(call.id, name)
            val exchange = if (call.name == askUserTool.name) {
                task.askUser(step, call, arguments)
            } else {
                task.publish(TaskEvent.Tool.Call(step, call))
                val result = if (call.name in request.disabledHostTools) {
                    ToolResult(error = "Tool disabled")
                } else {
                    task.trace.handler { tools.execute(call.name, arguments, offered[call.name]) }
                }
                ToolExchange(call, result)
            }
            currentCoroutineContext().ensureActive()
            val result = exchange.result
            task.publish(TaskEvent.Tool.Result(step, call.id, result))
            history += exchange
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
