package io.github.inquirydev.host

import io.github.inquirydev.HostUiKind
import io.github.inquirydev.Span
import io.github.inquirydev.SpanOperation
import io.github.inquirydev.SpanStatus
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskPauseReason
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TaskState
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolResult
import io.github.inquirydev.Trace
import io.github.inquirydev.WaitReason
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class TaskSummary(val title: String, val reason: String, val openHost: Boolean = false)

internal fun TaskState.summary(trace: Trace?): TaskSummary {
    when (val outcome = result) {
        is TaskResult.Completed -> return TaskSummary("Completed", "${outcome.steps} recorded steps")
        is TaskResult.Failed -> return TaskSummary("Failed", outcome.reason.name)
        TaskResult.Cancelled -> return TaskSummary("Cancelled", "Task execution has stopped.")
        TaskResult.LimitReached -> return TaskSummary("Limit reached", "The Task reached a configured limit.")
        null -> Unit
    }
    return when {
        pauseReason == TaskPauseReason.NetworkTimeout ->
            TaskSummary("Paused after network timeout", "Restore the connection, then resume from saved progress.")
        isInterrupted -> {
            val savedWait = when {
                pendingHostUi != null -> pendingHostUi?.kind?.summary()?.title
                pendingApproval != null -> "Waiting for approval"
                pendingQuestion != null -> "Waiting for an answer"
                pendingNetworkWait != null -> "Waiting for network"
                else -> null
            }
            val reason = "Saved progress is paused. Resume to continue."
            TaskSummary("Interrupted", if (savedWait == null) reason else "Last saved wait: $savedWait. $reason")
        }
        isQueued -> TaskSummary("Queued", "Waiting for another Task to release the execution slot.")
        pendingNetworkWait != null ->
            TaskSummary("Waiting for network", "The Task continues automatically if the connection returns before the wait expires.")
        pendingApproval != null -> TaskSummary("Waiting for approval", "Review the ${pendingApproval?.toolName} request in the Host.", true)
        pendingHostUi != null -> checkNotNull(pendingHostUi).kind.summary()
        pendingQuestion != null -> TaskSummary("Waiting for an answer", "Supply the requested information in the Host.", true)
        trace?.spans?.any { it.waitReason == WaitReason.Retry && it.status == SpanStatus.Running } == true ->
            TaskSummary("Waiting to retry", "The model attempt ended early. Inquiry will retry.")
        else -> TaskSummary("Running", if (step == 0) "Starting the Task." else "Working on step $step.")
    }
}

private fun HostUiKind.summary(): TaskSummary = when (this) {
    HostUiKind.Foreground ->
        TaskSummary("Waiting for Host screen", "Return to the Host to let its tool use the screen.", true)
    HostUiKind.AppSelection ->
        TaskSummary("Waiting for app selection", "Choose which app should handle the request in the Host.", true)
    HostUiKind.TargetAppGrant ->
        TaskSummary("Waiting for Target App Grant", "Review access for the selected app in the Host.", true)
    HostUiKind.ScreenTakeover ->
        TaskSummary("Waiting for Screen Takeover", "Confirm or cancel the switch in the Host.", true)
    HostUiKind.DataTransferApproval ->
        TaskSummary("Waiting for data transfer approval", "Review the recipient and data in the Host.", true)
    HostUiKind.FileSelection ->
        TaskSummary("Waiting for file selection", "Complete or cancel the selection in the Android picker.")
    HostUiKind.UiOperationGrant ->
        TaskSummary("Waiting for Target App Grant", "Review access in the Inquiry overlay over Logistics.")
    HostUiKind.UiOperationQuestion ->
        TaskSummary("Waiting for an answer in Logistics", "Answer the question in the Inquiry overlay over Logistics.")
    HostUiKind.UiOperationConsent ->
        TaskSummary("Waiting for screen reading consent", "Review this request over Logistics.")
    HostUiKind.UiOperationPaused ->
        TaskSummary("Screen reading paused", "Return to the Host to review the pause before continuing.", true)
    HostUiKind.SensitiveScreen ->
        TaskSummary("Waiting for sensitive screen handoff", "Handle the screen yourself, then return to the Host to continue.", true)
}

internal data class CallKey(val step: Int, val id: String)
internal data class CallRow(val key: CallKey, val name: String, val outcome: String, val events: List<String>)

/** Correlate step-local public events and exchanges with the redacted call key in Trace spans. */
internal class InspectorCalls {
    private data class SeenCall(var name: String? = null, var result: ToolResult? = null) {
        val events = linkedSetOf<String>()
    }

    private val observed = linkedMapOf<CallKey, SeenCall>()

    fun clear() = observed.clear()

    fun accept(event: TaskEvent.Tool) {
        val entry = observed.getOrPut(CallKey(event.stepId, event.toolCallId), ::SeenCall)
        when (event) {
            is TaskEvent.Tool.Call -> {
                entry.name = event.call.name
                entry.events += "Call received"
            }
            is TaskEvent.Tool.Result -> {
                entry.result = event.result
                entry.events += "Result received"
            }
            is TaskEvent.ApprovalRequested -> entry.events += "Approval requested · ${event.request.id}"
            is TaskEvent.ApprovalResolved -> entry.events += "Approval resolved · ${event.requestId}"
            is TaskEvent.HostUiRequested -> entry.events += "Host screen requested · ${event.request.id}"
            is TaskEvent.HostUiReturned -> entry.events += "Host screen returned · ${event.request.id}"
            is TaskEvent.QuestionAsked -> entry.events += "Question asked · ${event.question.id}"
            is TaskEvent.QuestionAnswered -> entry.events += "Question answered · ${event.answer.questionId}"
        }
    }

    fun rows(state: TaskState, trace: Trace?, taskId: String): List<CallRow> {
        val byStep = state.steps.associateBy { it.stepId }
        val keys = linkedSetOf<CallKey>()
        for (step in state.steps) {
            val ids = step.toolCallIds + step.exchanges.map { it.call.id } + step.userQuestions.map { it.toolCallId }
            keys += ids.map { CallKey(step.stepId, it) }
        }
        keys += observed.keys
        val keySource = trace ?: Trace(taskId, emptyList())
        return keys.sortedBy { it.step }.map { raw ->
            val key = CallKey(raw.step, keySource.callKey(raw.id))
            val step = byStep[raw.step]
            val exchange = step?.exchanges?.firstOrNull { it.call.id == raw.id }
            val events = observed[raw]
            val span = trace?.spans?.firstOrNull { it.operation == SpanOperation.Tool && it.matches(key) }
            val questions = step?.userQuestions.orEmpty().filter { it.toolCallId == raw.id }
            val name = span?.toolName ?: (exchange?.call?.name ?: events?.name)
                ?.takeIf { it in demoToolNames }
                ?: if (questions.isEmpty()) "Tool call" else "ask_user"
            val result = exchange?.result ?: events?.result
            val outcome = result?.display(name) ?: when {
                span?.status == SpanStatus.Interrupted -> "Interrupted · Outcome unknown"
                state.result != null || state.isInterrupted -> "No result recorded"
                else -> "Result pending"
            }
            val labels = events?.events.orEmpty() + questions.flatMap { question ->
                val asked = "Question asked · ${question.id}"
                if (step?.userAnswers.orEmpty().any { it.questionId == question.id }) {
                    listOf(asked, "Question answered · ${question.id}")
                } else listOf(asked)
            }
            CallRow(key, name, outcome, labels.distinct())
        }
    }
}

internal val demoTools = listOf("search_notes", "edit_note", "show_preview", "increment_recovery_counter", "ask_user")
internal val handoffTools = listOf("open_url", "share_text", "share_file", "compose_email", "compose_sms", "dial", "open_map") +
    listOfNotNull("track_order".takeIf { OrderTrackingDemo.enabled })
internal val pickerTools = listOf("pick_content", "open_document", "create_document")
private val demoToolNames = demoTools + "find_apps_for_action" + handoffTools + pickerTools +
    listOfNotNull("weekly_pdf".takeIf { PdfDemo.enabled }, "register_sample_pdf".takeIf { ShareDemo.enabled })

private fun ToolResult.display(tool: String) = when {
    interrupted -> "Interrupted · Outcome unknown"
    rejected -> "Rejected"
    error != null -> "Tool reported an error"
    tool in handoffTools && ((value as? JsonObject)?.get("status") as? JsonPrimitive)?.content == "unconfirmed" ->
        "Handed off · Outcome unconfirmed"
    screen || format == ToolResult.Format.ScreenOmitted -> "Screen result"
    format == ToolResult.Format.Truncated -> "Result returned · Truncated"
    format == ToolResult.Format.Summary -> "Result returned · Summary"
    value == null -> "Completed · No value returned"
    else -> "Result returned · Full"
}

internal fun Span.matches(key: CallKey) = stepId == key.step && toolCallId == key.id

internal fun Span.title(): String = when (operation) {
    SpanOperation.Task -> "Task execution"
    SpanOperation.Step -> "Step $stepId"
    SpanOperation.Model -> "Model attempt $attempt" + (modelClientId?.let { " · $it" } ?: "")
    SpanOperation.Tool -> toolName ?: "Tool"
    SpanOperation.Wait -> when (waitReason) {
        WaitReason.Queue -> "Wait · Queue"
        WaitReason.Approval -> "Wait · Approval"
        WaitReason.Question -> "Wait · User answer"
        WaitReason.Retry -> "Wait · Model retry"
        WaitReason.HostUi -> "Wait · Host screen"
        WaitReason.Network -> "Wait · Network"
        WaitReason.AppSelection -> "Wait · App selection"
        WaitReason.TargetAppGrant -> "Wait · Target App Grant"
        WaitReason.ScreenTakeover -> "Wait · Screen Takeover"
        WaitReason.FileSelection -> "Wait · File selection"
        WaitReason.SensitiveScreen -> "Wait · Sensitive screen handoff"
        null -> "Wait"
    }
    SpanOperation.HostOperation -> toolOperation?.name ?: "Host operation"
}

internal fun Span.statusLine(): String = listOfNotNull(
    status.name, durationMillis?.let { "$it ms" }, error?.name,
).joinToString(" · ")

internal fun Span.identifiers(): String = buildString {
    append("Span #$id")
    parentId?.let { append("  ·  Parent #$it") }
    stepId?.let { append("  ·  Step $it") }
    toolCallId?.let { append("\nCall $it") }
}

internal fun Trace?.elapsed(liveTask: Boolean): String {
    val root = this?.spans?.firstOrNull() ?: return "unavailable"
    root.durationMillis?.let { return "$it ms" }
    if (root.status != SpanStatus.Running) return "unavailable"
    if (!liveTask) return "pending final span"
    val seconds = (System.currentTimeMillis() - root.startedAtEpochMillis).coerceAtLeast(0) / 1000
    return "${seconds}s (live)"
}

internal fun Trace.reportedUsage(): TokenUsage? {
    val reported = spans.mapNotNull { it.usage }
    if (reported.isEmpty()) return null
    return TokenUsage(reported.sumOf { it.inputTokens }, reported.sumOf { it.outputTokens })
}

internal fun TokenUsage.display() = "$inputTokens input · $outputTokens output tokens"
