package io.github.inquirydev.host

import android.app.Application
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelClient
import io.github.inquirydev.QuestionModelClient
import io.github.inquirydev.TokenUsage
import kotlinx.coroutines.delay

internal const val SCRIPTED = "scripted"
internal const val SCRIPTED_QUESTION = "scripted-question"
internal const val QUESTION_DEMO_INSTRUCTION = "Prepare notes for a week"

class HostApplication : Application() {
    lateinit var inquiry: Inquiry
        private set

    override fun onCreate() {
        super.onCreate()
        inquiry = Inquiry(
            mapOf(SCRIPTED to ::ScriptedModelClient, SCRIPTED_QUESTION to ::scriptedQuestionModel),
            noBackupFilesDir.resolve("tasks"),
        )
    }
}

private class ScriptedModelClient : ModelClient {
    override suspend fun generate(instruction: String, emitText: suspend (String) -> Unit): TokenUsage {
        val prefix = "Offline reply: "
        emitText(prefix)
        delay(600)
        emitText(instruction)

        return TokenUsage(tokens(instruction), tokens(prefix + instruction))
    }
}

private fun scriptedQuestionModel() = QuestionModelClient { instruction, askUser, emitText ->
    val answer = askUser("Which week should I prepare notes for?")
    val result = "Preparing notes for ${answer.text}."
    emitText(result)
    TokenUsage(tokens(instruction) + tokens(answer.text), tokens(result))
}

// The demo models treat each whitespace-delimited word as a token.
private fun tokens(text: String) = Regex("\\S+").findAll(text).count().toLong()
