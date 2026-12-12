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

class HostApplication : Application() {
    val notes = Notes()
    lateinit var inquiry: Inquiry
        private set

    override fun onCreate() {
        super.onCreate()
        inquiry = Inquiry(mapOf(SCRIPTED to ::ScriptedModelClient), noBackupFilesDir.resolve("tasks"))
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

    private fun tokens(text: String) = Regex("\\S+").findAll(text).count().toLong()
}
