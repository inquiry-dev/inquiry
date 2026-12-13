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

internal sealed interface Review {
    data object Idle : Review
    data object Starting : Review
    data class Running(val id: String, val controlledNetwork: Boolean = false) : Review
    data class Paused(val id: String) : Review
    data object Blocked : Review
}

class HostApplication : Application() {
    internal val review = MutableStateFlow<Review>(Review.Idle)
    internal val reviewOnline = MutableStateFlow(true)
    val notes = Notes()
    internal lateinit var recovery: RecoveryDemo
        private set
    lateinit var inquiry: Inquiry
        private set

    override fun onCreate() {
        super.onCreate()
        recovery = RecoveryDemo(noBackupFilesDir.resolve("recovery-counter"))
        inquiry = Inquiry(
            mapOf(
                SCRIPTED to ::ScriptedModelClient,
                SCRIPTED_QUESTION to ::scriptedQuestionModel,
                EDIT_DEMO to { editModel(notes) },
                REVIEW to ::reviewModel,
                RECOVERY to recovery::model,
                NETWORK_REVIEW to ::networkReviewModel,
