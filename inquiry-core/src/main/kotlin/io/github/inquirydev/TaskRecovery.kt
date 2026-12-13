package io.github.inquirydev

import kotlinx.serialization.Serializable

/** Saved atomically with the Task record, never inferred from diagnostics. */
@Serializable
internal data class TaskCheckpoint(
    val calls: List<ToolCall> = emptyList(),
    val handlerStarted: Boolean = false,
    val renewApproval: Boolean = false,
    val modelStep: Int = 0,
    val usage: TokenUsage = TokenUsage(0, 0),
    val lastUsage: TokenUsage = TokenUsage(0, 0),
    val completed: Boolean = false,
    val generatedFiles: List<String> = emptyList(),
) {
    fun matches(record: TaskRecord): Boolean {
        val step = record.steps.lastOrNull()
        if (modelStep !in 0..(step?.stepId ?: 0)) return false
        if (calls.isEmpty()) return !handlerStarted && record.pendingApproval == null && step?.pendingHostUi == null
        if (step == null || step.stepId != modelStep || completed) return false
        val first = calls.first()
        if (handlerStarted && first.id !in step.toolCallIds) return false
        if (step.pendingHostUi?.let { !handlerStarted || it.toolCallId != first.id } == true) return false
        if (record.pendingApproval?.let { it.toolCallId != first.id || it.toolName != first.name } == true) return false
        val finishedCalls = step.exchanges.map { it.call.id }.toSet()
        return calls.none { it.id in finishedCalls } && calls.map { it.id }.distinct().size == calls.size
    }
}

internal data class SavedTask(
    val record: TaskRecord,
    val checkpoint: TaskCheckpoint?,
    val checkpointUnreadable: Boolean = false,
) {
    fun canResume(): Boolean {
        if (checkpointUnreadable) return false
        if (checkpoint == null) {
            // Legacy writers could persist visible progress without the information
            // needed to distinguish an unstarted call from an unreported effect.
            return record.steps.isEmpty() && record.pendingApproval == null && record.pendingQuestion == null
        }
        return record.steps.none { step ->
            val knownCalls = checkpoint.takeIf { it.modelStep == step.stepId }?.calls.orEmpty()
            step.toolCallIds.any { id ->
                step.exchanges.none { it.call.id == id } &&
                    step.userQuestions.none { it.toolCallId == id } &&
                    knownCalls.none { it.id == id }
            }
        }
    }

    /** Project a dead handler as unknown, without writing anything on passive reads. */
    fun parked(): SavedTask {
        val progress = checkpoint ?: return this
        if (!progress.handlerStarted) return this
        val call = progress.calls.first()
        val step = record.steps.last()
        val interrupted = ToolExchange(call, ToolResult(error = "Interrupted: outcome unknown", interrupted = true))
        return SavedTask(
            record.copy(steps = record.steps.dropLast(1) + step.copy(
                exchanges = step.exchanges + interrupted, pendingHostUi = null,
            )),
            progress.copy(calls = progress.calls.drop(1), handlerStarted = false, renewApproval = false),
        )
    }

    fun forResume(): SavedTask {
        val parked = parked()
        val progress = parked.checkpoint
        val recordedCall = progress?.calls?.firstOrNull()?.id in parked.record.steps.lastOrNull()?.toolCallIds.orEmpty()
        return SavedTask(
            parked.record.copy(pendingQuestion = null, pendingApproval = null),
            progress?.copy(renewApproval = progress.renewApproval || recordedCall),
        )
    }
}
