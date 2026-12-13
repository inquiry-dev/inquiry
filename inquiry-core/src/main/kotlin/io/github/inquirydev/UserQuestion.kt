package io.github.inquirydev

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val askUserTool = ToolDefinition(
    "ask_user",
    "Ask the User for missing information. An answer never grants approval.",
    """{"type":"object","properties":{"prompt":{"type":"string","minLength":1}},
        "required":["prompt"],"additionalProperties":false}""",
)

internal suspend fun TaskHandle.askUser(step: Int, call: ToolCall, arguments: JsonObject): ToolExchange {
    val prompt = arguments["prompt"] as? JsonPrimitive
    if (arguments.size != 1 || prompt == null || !prompt.isString || prompt.content.isBlank()) {
        publish(TaskEvent.Tool.Call(step, call))
        return ToolExchange(call, ToolResult(error = "Invalid arguments"))
    }
    val saved = state.value.steps.last()
    val question = saved.userQuestions.lastOrNull { it.toolCallId == call.id }
    val answer = saved.userAnswers.firstOrNull { it.questionId == question?.id }
    return ToolExchange(call, ToolResult(), answer ?: askUser(prompt.content, call))
}

@Serializable
data class UserQuestion(
    val id: String,
    val prompt: String,
    val toolCallId: String,
    val expiresAtEpochMillis: Long,
)

/** A direct User reply, carried as its own type in model input and Task records. */
@Serializable
data class UserAnswer(val questionId: String, val text: String)

enum class AnswerResult { Applied, NoLongerPending }

internal class QuestionExpired : Exception()

/** Compatibility adapter for scripts without Host Tools. Use ToolModelClient for multi-step Tasks. */
fun interface QuestionModelClient : ModelClient {
    /** Invoke callbacks during this call. Asking suspends until the User replies or the wait ends. */
    suspend fun generate(
        instruction: String,
        askUser: suspend (String) -> UserAnswer,
        emitText: suspend (String) -> Unit,
    ): TokenUsage

    override suspend fun generate(instruction: String, emitText: suspend (String) -> Unit): TokenUsage =
        generate(instruction, { error("No question tool was offered") }, emitText)
}
