package io.github.inquirydev

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The only state retained while a sensitive-screen handoff is pending across a process
 * restart: which call is parked, its classification category, the target app package and
 * whether an effect already happened, with an optional deadline timestamp. The pending
 * call's arguments are redacted from persisted storage.
 */
@Serializable
internal data class SensitiveHandoffPending(
    val toolCallId: String,
    val category: String,
    val targetPackage: String,
    val executed: Boolean = false,
    val launched: Boolean = false,
    val accepted: Boolean? = null,
    /** Older read checkpoints set this to false even for Sensitive Screens. */
    val resumeInHandoff: Boolean = true,
    val deadlineEpochMillis: Long? = null,
    /** False only when the parked call never held a Target App Grant; null when unrecorded. */
    val grantHeld: Boolean? = null,
) {
    fun resumesHandoff() = resumeInHandoff || SensitiveScreenReason.entries.any { it.code == category }
}

internal class SensitiveHandoffExpired : Exception()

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
    val sensitiveHandoff: SensitiveHandoffPending? = null,
    val runDeadlineEpochMillis: Long? = null,
    val retryNotBeforeEpochMillis: Long? = null,
    val retryDeclined: Boolean = false,
) {
    fun targetFor(action: String) = handoffTargets[action]
        ?: urlTarget.takeIf { action == OPEN_URL }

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
        if (sensitiveHandoff != null && sensitiveHandoff.toolCallId != first.id) return false
        if (step.pendingHostUi?.let { !handlerStarted || it.toolCallId != first.id } == true) return false
        if (record.pendingApproval?.let { it.toolCallId != first.id || it.toolName != first.name } == true) return false
        val finishedCalls = step.exchanges.map { it.call.id }.toSet()
        return calls.none { it.id in finishedCalls } && calls.map { it.id }.distinct().size == calls.size
    }
}

internal fun deadlineAfter(now: Long, durationMillis: Long): Long =
    now + minOf(durationMillis, Long.MAX_VALUE - now)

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
        // A pending sensitive handoff is not an unknown generic interruption: the call
        // stays parked in its handoff (arguments already redacted on disk) until the
        // User personally continues after a restart. No interrupted exchange is
        // projected, so no parameters reach the model and nothing is replayed.
        if (progress.sensitiveHandoff?.resumesHandoff() == true) return this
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
                sensitiveHandoff = null,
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
            progress?.copy(
                renewApproval = progress.renewApproval || recordedCall,
                // Re-dispatching the parked call in handoff-wait mode (never replaying
                // its action) must be allowed to start its handler again; the sensitive
                // pending state itself is kept until the User continues and the
                // continuation is verified.
                handlerStarted = if (progress?.sensitiveHandoff?.resumesHandoff() == true) false else progress.handlerStarted,
            ),
        )
    }
}
