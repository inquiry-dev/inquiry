package io.github.inquirydev.host

import android.app.Application
import android.widget.TextView
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.NetworkModelClient
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.ToolResult
import io.github.inquirydev.withHostUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement

internal const val SCRIPTED = "scripted"
internal const val REVIEW = "scripted-review"
internal const val NETWORK_REVIEW = "scripted-network-review"
internal const val FIND_MEETINGS = "Find this week's meeting notes"
internal const val EDIT_DEMO = "edit-demo"
internal const val SCRIPTED_QUESTION = "scripted-question"
internal const val QUESTION_DEMO_INSTRUCTION = "Prepare notes for a week"
internal const val SUMMARIZE_MEETINGS = "Summarize this week's meeting notes"
internal const val LAST_MEETING = "What was the last meeting about?"
internal const val CREATE_WEEKLY_PDF = "Create weekly PDF"
internal const val WEEKLY_PDF_MODEL = "scripted-weekly-pdf"

internal sealed interface Review {
    data object Idle : Review
    data object Starting : Review
    data class Running(val id: String, val controlledNetwork: Boolean = false, val pdf: Boolean = false) : Review
    data class Paused(val id: String) : Review
    data object Blocked : Review
    data object SummaryUnavailable : Review
}

class HostApplication : Application() {
    internal val review = MutableStateFlow<Review>(Review.Idle)
    internal val reviewOnline = MutableStateFlow(true)
    internal var lastPdfTaskId: String? = null
    internal val pdfReady by lazy { PdfDemo.install(this) }
    internal val logistics = LogisticsDemo()
    val notes = Notes()
    internal lateinit var recovery: RecoveryDemo
        private set
    lateinit var inquiry: Inquiry
        internal set
    internal lateinit var modelClientIds: Set<String>
        private set

    override fun onCreate() {
        super.onCreate()
        recovery = RecoveryDemo(noBackupFilesDir.resolve("recovery-counter"))
        val models = mapOf(
            SCRIPTED to ::ScriptedModelClient,
            SCRIPTED_QUESTION to ::scriptedQuestionModel,
            EDIT_DEMO to { editModel(notes) },
            REVIEW to ::reviewModel,
            RECOVERY to recovery::model,
            NETWORK_REVIEW to ::networkReviewModel,
        ) + logistics.models() + DeveloperMenu.models() + PdfDemo.models(this) +
            OrderTrackingDemo.models() + ShareDemo.models() + LiveModelRegistry.models()
        modelClientIds = models.keys
        val records = noBackupFilesDir.resolve("tasks")
        inquiry = Inquiry(this, models, records, connectivity = reviewOnline)
        logistics.install(this)
        OrderTrackingDemo.install(this, inquiry)
        notes.register(inquiry)
        recovery.register(this)
        ShareDemo.install(this)
        DeveloperMenu.install(this)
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
        MainScope().launch { refreshRecoveryNotice() }
    }
}

private fun networkReviewModel() = object : ToolModelClient, NetworkModelClient {
    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        emit(ModelOutput.Text("The simulated network review finished."))
        return TokenUsage(0, 0)
    }
}

class ScriptedModelClient : ToolModelClient {
    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        val instruction = request.instruction
        if (instruction.equals(FIND_MEETINGS, ignoreCase = true) ||
            instruction.equals(SUMMARIZE_MEETINGS, ignoreCase = true)
        ) return search(request, emit)
        if (instruction.equals(LAST_MEETING, ignoreCase = true)) {
            val previous = request.conversation.lastOrNull()
            val data = previous?.steps?.flatMap { it.exchanges }
                ?.lastOrNull { it.call.name == "search_notes" }?.result
                ?.takeIf { it.format == ToolResult.Format.Full }?.value
            val last = data?.let { Json.decodeFromJsonElement<List<Note>>(it).lastOrNull() }
            val answer = last?.let { "${it.date} · ${it.text}" } ?: "No earlier meeting found."
            emit(ModelOutput.Text(answer))
            return TokenUsage(tokens(instruction) + tokens(data?.toString().orEmpty()), tokens(answer))
        }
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
        val answer = when (val value = result?.value?.takeIf { result.format == ToolResult.Format.Full }) {
            null -> result?.error ?: "The complete note search is unavailable."
            else -> {
                val notes = Json.decodeFromJsonElement<List<Note>>(value)
                when {
                    notes.isEmpty() -> "No meetings found this week."
                    request.instruction.equals(SUMMARIZE_MEETINGS, ignoreCase = true) -> {
                        val count = if (notes.size == 1) "1 meeting note" else "${notes.size} meeting notes"
                        notes.joinToString("\n", prefix = "$count this week\n") {
                            "${it.date} · ${it.text.substringAfter(" — ")}"
                        }
                    }
                    else -> notes.joinToString("\n") { "${it.date} · ${it.text}" }
                }
            }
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
