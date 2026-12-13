package io.github.inquirydev

import kotlinx.serialization.SerialName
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
    val partialRetries: Int = 0,
    val remainingRunMillis: Long? = null,
    val urlTarget: UrlTarget? = null,
    val urlHandoffs: Int = 0,
    @SerialName("urlHandlerLaunched") val handoffLaunched: Boolean = false,
    val documentTargets: Map<String, UrlTarget> = emptyMap(),
    val handoffTargets: Map<String, UrlTarget> = emptyMap(),
    val handoffActions: List<String> = emptyList(),
    val rejectedTransfers: Set<String> = emptySet(),
) {
    fun targetFor(action: HandoffAction) = handoffTargets[action.toolName]
        ?: urlTarget.takeIf { action == HandoffAction.OpenUrl }

    fun matches(record: TaskRecord): Boolean {
        val step = record.steps.lastOrNull()
        val lastStep = step?.stepId ?: 0
        if (modelStep !in (lastStep - 1).coerceAtLeast(0)..lastStep) return false
        if (handoffLaunched && !handlerStarted) return false
        if (completed && (record.pendingNetworkWait != null || record.pendingQuestion != null)) return false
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
    val implicitLegacyAppScope: Boolean = false,
) {
    fun canResume(): Boolean {
        if (checkpointUnreadable) return false
        if (checkpoint == null && record.networkCheckpoint == null) {
            // Legacy writers could persist visible progress without the information
            // needed to distinguish an unstarted call from an unreported effect.
            return record.steps.isEmpty() && record.pendingApproval == null && record.pendingQuestion == null
        }
        if (checkpoint == null && (record.pauseReason != TaskPauseReason.NetworkTimeout ||
            record.pendingApproval != null || record.pendingQuestion != null || record.pendingHostUi != null)
        ) return false
        return record.steps.none { step ->
            val knownCalls = checkpoint?.takeIf { it.modelStep == step.stepId }?.calls.orEmpty()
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
        val result = if (progress.handoffLaunched) {
            unconfirmedHandoff
        } else {
            ToolResult(error = "Interrupted: outcome unknown", interrupted = true)
        }
        return copy(
            record = record.copy(steps = record.steps.dropLast(1) + step.copy(
                exchanges = step.exchanges + ToolExchange(call, result),
            )),
            checkpoint = progress.copy(
                calls = progress.calls.drop(1), handlerStarted = false, renewApproval = false, handoffLaunched = false,
            ),
        )
    }

    fun forResume(): SavedTask {
        val parked = parked()
        val progress = parked.checkpoint ?: parked.record.networkCheckpoint?.let { network ->
            TaskCheckpoint(
                modelStep = parked.record.steps.lastOrNull()?.stepId ?: 0,
                usage = network.usage,
                lastUsage = network.previousUsage,
                generatedFiles = network.fileIds,
                partialRetries = network.partialRetries,
                remainingRunMillis = network.remainingRunMillis,
            )
        }
        val recordedCall = progress?.calls?.firstOrNull()?.id in parked.record.steps.lastOrNull()?.toolCallIds.orEmpty()
        val request = parked.record.request
        val appScope = if (implicitLegacyAppScope) {
            // Older writers may have saved the Task before Android handoffs were available.
            // Preserve explicit and previously locked targets when the old record has them.
            (request.targetApps.values + listOfNotNull(progress?.urlTarget?.packageName) +
                progress?.handoffTargets.orEmpty().values.map { it.packageName } +
                progress?.documentTargets.orEmpty().values.map { it.packageName }).toSet()
        } else request.allowedApps
        return SavedTask(
            parked.record.copy(
                request = request.copy(allowedApps = appScope),
                steps = parked.record.steps.clearHostUi(), pendingQuestion = null,
                pendingApproval = null, pendingNetworkWait = null,
            ),
            progress?.copy(renewApproval = progress.renewApproval || recordedCall),
        )
    }
}
