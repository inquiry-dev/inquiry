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
}

internal data class SavedTask(val record: TaskRecord, val checkpoint: TaskCheckpoint?) {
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
        return SavedTask(
            record.copy(steps = record.steps.dropLast(1) + step.copy(
                exchanges = step.exchanges + ToolExchange(call, result),
                pendingHostUi = step.pendingHostUi?.takeIf { it.kind == HostUiKind.FileSelection },
            )),
            progress.copy(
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
        return SavedTask(
            parked.record.copy(
                steps = parked.record.steps.clearHostUi(), pendingQuestion = null,
                pendingApproval = null, pendingNetworkWait = null,
            ),
            progress?.copy(renewApproval = progress.renewApproval || recordedCall),
        )
    }

    fun hasUnidentifiedCall(): Boolean = record.steps.any { step ->
        val knownCalls = checkpoint?.takeIf { it.modelStep == step.stepId }?.calls.orEmpty()
        step.toolCallIds.any { id ->
            step.exchanges.none { it.call.id == id } &&
                step.userQuestions.none { it.toolCallId == id } &&
                knownCalls.none { it.id == id }
        }
    }
}
