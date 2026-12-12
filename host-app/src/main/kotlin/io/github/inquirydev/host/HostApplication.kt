package io.github.inquirydev.host

import android.app.Application
import android.widget.TextView
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.withHostUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement

internal const val SCRIPTED = "scripted"
internal const val REVIEW = "scripted-review"
internal const val FIND_MEETINGS = "Find this week's meeting notes"
internal const val SCRIPTED_QUESTION = "scripted-question"
internal const val QUESTION_DEMO_INSTRUCTION = "Prepare notes for a week"

internal sealed interface Review {
    data object Idle : Review
    data object Starting : Review
    data class Running(val id: String) : Review
    data object Blocked : Review
}

class HostApplication : Application() {
    internal val review = MutableStateFlow<Review>(Review.Idle)
    val notes = Notes()
    lateinit var inquiry: Inquiry
        private set

    override fun onCreate() {
        super.onCreate()
        inquiry = Inquiry(
            mapOf(
                SCRIPTED to ::ScriptedModelClient,
                SCRIPTED_QUESTION to ::scriptedQuestionModel,
                REVIEW to ::reviewModel,
            ),
            noBackupFilesDir.resolve("tasks"),
        )
        notes.register(inquiry)
        inquiry.tools.register("show_preview", "Focus the summary in Inquiry", """{"type":"object"}""") {
            withHostUi { activity ->
                activity.findViewById<TextView>(R.id.reply).apply {
                    isFocusableInTouchMode = true
                    requestFocus()
                }
                Unit
            }
            null
        }
    }
}

class ScriptedModelClient : ToolModelClient {
    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        val instruction = request.instruction
        if (instruction.equals(FIND_MEETINGS, ignoreCase = true)) return search(request, emit)
        val prefix = "Offline reply: "
        emit(ModelOutput.Text(prefix))
        delay(600)
        emit(ModelOutput.Text(instruction))

        return TokenUsage(tokens(instruction), tokens(prefix + instruction))
    }

    private suspend fun search(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        if (request.history.isEmpty() && request.tools.any { it.name == "search_notes" }) {
            val arguments = Json.encodeToString(Search("2026-12-07", "2026-12-14", "meeting"))
            emit(ModelOutput.Call(ToolCall("notes-1", "search_notes", arguments)))
            return TokenUsage(tokens(request.instruction), tokens(arguments))
        }
        val result = request.history.lastOrNull()?.result
        val answer = when (val value = result?.value) {
            null -> result?.error ?: "Note search is unavailable."
            else -> Json.decodeFromJsonElement<List<Note>>(value)
                .joinToString("\n") { "${it.date} · ${it.text}" }
                .ifEmpty { "No meetings found this week." }
        }
        emit(ModelOutput.Text(answer))
        return TokenUsage(tokens(request.instruction) + tokens(result?.value?.toString().orEmpty()), tokens(answer))
    }
}

private fun reviewModel() = ToolModelClient { request, emit ->
    if (request.history.size < 3) delay(3_000)
    when (request.history.size) {
        0 -> {
            val arguments = Json.encodeToString(Search("2026-12-07", "2026-12-14", "meeting"))
            emit(ModelOutput.Call(ToolCall("meetings", "search_notes", arguments)))
        }
        1 -> {
            val prompt = """{"prompt":"What title should the meeting summary use?"}"""
            emit(ModelOutput.Call(ToolCall("title", "ask_user", prompt)))
        }
        2 -> {
            val title = requireNotNull(request.history[1].userAnswer).text
            val notes = Json.decodeFromJsonElement<List<Note>>(requireNotNull(request.history.first().result.value))
            emit(ModelOutput.Text(title + "\n" + notes.joinToString("\n") { it.text }))
            emit(ModelOutput.Call(ToolCall("summary", "show_preview", "{}")))
        }
    }
    TokenUsage(0, 0)
}

private fun scriptedQuestionModel() = ToolModelClient { request, emit ->
    if (request.history.isEmpty()) {
        val arguments = """{"prompt":"Which week should I prepare notes for?"}"""
        emit(ModelOutput.Call(ToolCall("week-1", "ask_user", arguments)))
        TokenUsage(tokens(request.instruction), tokens(arguments))
    } else {
        val answer = requireNotNull(request.history.single().userAnswer)
        val result = "Preparing notes for ${answer.text}."
        emit(ModelOutput.Text(result))
        TokenUsage(tokens(request.instruction) + tokens(answer.text), tokens(result))
    }
}

// The demo models treat each whitespace-delimited word as a token.
private fun tokens(text: String) = Regex("\\S+").findAll(text).count().toLong()
