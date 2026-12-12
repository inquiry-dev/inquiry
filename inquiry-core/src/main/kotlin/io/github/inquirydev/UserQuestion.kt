package io.github.inquirydev

import kotlinx.serialization.Serializable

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

/** A Model Client that can invoke the Harness's built-in question tool. */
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
