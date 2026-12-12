package io.github.inquirydev.host

import android.app.Application
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement

internal const val SCRIPTED = "scripted"
internal const val FIND_MEETINGS = "Find this week's meeting notes"
internal const val EDIT_DEMO = "edit-demo"
internal const val SCRIPTED_QUESTION = "scripted-question"
internal const val QUESTION_DEMO_INSTRUCTION = "Prepare notes for a week"

class HostApplication : Application() {
    val notes = Notes()
    lateinit var inquiry: Inquiry
        private set

    override fun onCreate() {
        super.onCreate()
        inquiry = Inquiry(
            mapOf(
                SCRIPTED to ::ScriptedModelClient,
                SCRIPTED_QUESTION to ::scriptedQuestionModel,
                EDIT_DEMO to { editModel(notes) },
            ),
            noBackupFilesDir.resolve("tasks"),
        )
        notes.register(inquiry)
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

private fun editModel(notes: Notes) = ToolModelClient { request, emit ->
    val output = if (request.history.isEmpty()) {
        val original = notes.all().singleOrNull { it.date == "2026-12-10" }
        if (original == null) {
            emit(ModelOutput.Text("Expected one note for December 10."))
            return@ToolModelClient TokenUsage(tokens(request.instruction), 6)
        }
        val replacement = if (original.text.endsWith(" at 4 PM")) {
            original.text.removeSuffix(" at 4 PM")
        } else {
            original.text + " at 4 PM"
        }
        val edit = EditNote(original, replacement)
        val arguments = Json.encodeToString(edit)
        emit(ModelOutput.Call(ToolCall("edit-1", "edit_note", arguments)))
        arguments
    } else {
        val result = request.history.single().result
        val text = when {
            result.rejected -> "Edit rejected. The note is unchanged."
            result.error != null -> "Could not edit the note. Check its current text."
            else -> "Updated the December 10 note."
        }
        emit(ModelOutput.Text(text))
        text
    }
    TokenUsage(tokens(request.instruction), tokens(output))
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
