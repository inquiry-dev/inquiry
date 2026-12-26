package io.github.inquirydev

import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class TaskRequest(
    val instruction: String,
    val modelClientId: String,
    val disabledHostTools: Set<String> = emptySet(),
    /** A positive timeout per question. Long.MAX_VALUE waits until answered or cancelled. */
    val questionTimeoutMillis: Long = Long.MAX_VALUE,
    val limits: TaskLimits = TaskLimits(),
    val approvalTimeoutMillis: Long = Long.MAX_VALUE,
    /** Null allows any eligible Target App. An empty set allows none. */
    val allowedApps: Set<String>? = null,
    /** Package names chosen by the Host App's structured UI, keyed by action name. */
    val targetApps: Map<String, String> = emptyMap(),
    /** Exact URLs supplied directly by the User through a dedicated Host input. */
    val directUrls: Set<String> = emptySet(),
    /** Names of App Integration actions available to this Task. Null allows every registered action. */
    val integrations: Set<String>? = null,
    /** Untrusted text supplied by the host, kept separate from the user's instruction. */
    val externalData: String? = null,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        instruction: String,
        modelClientId: String,
        disabledHostTools: Set<String> = emptySet(),
        questionTimeoutMillis: Long = Long.MAX_VALUE,
        limits: TaskLimits = TaskLimits(),
        approvalTimeoutMillis: Long = Long.MAX_VALUE,
        allowedApps: Set<String>? = null,
        targetApps: Map<String, String> = emptyMap(),
        directUrls: Set<String> = emptySet(),
        integrations: Set<String>? = null,
    ) : this(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, allowedApps, targetApps, directUrls, integrations, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        instruction: String = this.instruction,
        modelClientId: String = this.modelClientId,
        disabledHostTools: Set<String> = this.disabledHostTools,
        questionTimeoutMillis: Long = this.questionTimeoutMillis,
        limits: TaskLimits = this.limits,
        approvalTimeoutMillis: Long = this.approvalTimeoutMillis,
        allowedApps: Set<String>? = this.allowedApps,
        targetApps: Map<String, String> = this.targetApps,
        directUrls: Set<String> = this.directUrls,
        integrations: Set<String>? = this.integrations,
    ) = copy(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, allowedApps, targetApps, directUrls, integrations, externalData)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        instruction: String,
        modelClientId: String,
        disabledHostTools: Set<String> = emptySet(),
        questionTimeoutMillis: Long = Long.MAX_VALUE,
        limits: TaskLimits = TaskLimits(),
        approvalTimeoutMillis: Long = Long.MAX_VALUE,
        allowedApps: Set<String>? = null,
        targetApps: Map<String, String> = emptyMap(),
        directUrls: Set<String> = emptySet(),
    ) : this(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, allowedApps, targetApps, directUrls, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        instruction: String = this.instruction,
        modelClientId: String = this.modelClientId,
        disabledHostTools: Set<String> = this.disabledHostTools,
        questionTimeoutMillis: Long = this.questionTimeoutMillis,
        limits: TaskLimits = this.limits,
        approvalTimeoutMillis: Long = this.approvalTimeoutMillis,
        allowedApps: Set<String>? = this.allowedApps,
        targetApps: Map<String, String> = this.targetApps,
        directUrls: Set<String> = this.directUrls,
    ) = copy(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, allowedApps, targetApps, directUrls, integrations)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        instruction: String,
        modelClientId: String,
        disabledHostTools: Set<String> = emptySet(),
        questionTimeoutMillis: Long = Long.MAX_VALUE,
        limits: TaskLimits = TaskLimits(),
        approvalTimeoutMillis: Long = Long.MAX_VALUE,
    ) : this(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, null, emptyMap(), emptySet())

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        instruction: String = this.instruction,
        modelClientId: String = this.modelClientId,
        disabledHostTools: Set<String> = this.disabledHostTools,
        questionTimeoutMillis: Long = this.questionTimeoutMillis,
        limits: TaskLimits = this.limits,
        approvalTimeoutMillis: Long = this.approvalTimeoutMillis,
    ) = copy(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, allowedApps, targetApps, directUrls, integrations, externalData)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        instruction: String,
        modelClientId: String,
        disabledHostTools: Set<String> = emptySet(),
        questionTimeoutMillis: Long = Long.MAX_VALUE,
        approvalTimeoutMillis: Long = Long.MAX_VALUE,
    ) : this(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, TaskLimits(), approvalTimeoutMillis)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        instruction: String = this.instruction,
        modelClientId: String = this.modelClientId,
        disabledHostTools: Set<String> = this.disabledHostTools,
        questionTimeoutMillis: Long = this.questionTimeoutMillis,
        approvalTimeoutMillis: Long = this.approvalTimeoutMillis,
    ) = copy(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, allowedApps, targetApps, directUrls, integrations)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    @JvmName("component5")
    fun approvalTimeoutMillisComponent(): Long = approvalTimeoutMillis

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        instruction: String,
        modelClientId: String,
        disabledHostTools: Set<String> = emptySet(),
        questionTimeoutMillis: Long = Long.MAX_VALUE,
        limits: TaskLimits = TaskLimits(),
    ) : this(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits, Long.MAX_VALUE)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        instruction: String = this.instruction,
        modelClientId: String = this.modelClientId,
        disabledHostTools: Set<String> = this.disabledHostTools,
        questionTimeoutMillis: Long = this.questionTimeoutMillis,
        limits: TaskLimits = this.limits,
    ) = copy(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, allowedApps, targetApps, directUrls, integrations)

    // Preserve the original constructors and copy defaults for already compiled callers.
    @JvmOverloads
    constructor(instruction: String, modelClientId: String, disabledHostTools: Set<String> = emptySet()) :
        this(instruction, modelClientId, disabledHostTools, Long.MAX_VALUE)

    constructor(instruction: String, modelClientId: String, questionTimeoutMillis: Long) :
        this(instruction, modelClientId, emptySet(), questionTimeoutMillis, TaskLimits())

    constructor(
        instruction: String, modelClientId: String, disabledHostTools: Set<String> = emptySet(),
        questionTimeoutMillis: Long,
    ) : this(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, TaskLimits())

    constructor(
        instruction: String, modelClientId: String, disabledHostTools: Set<String> = emptySet(),
        limits: TaskLimits,
    ) : this(instruction, modelClientId, disabledHostTools, Long.MAX_VALUE, limits)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        instruction: String = this.instruction,
        modelClientId: String = this.modelClientId,
        disabledHostTools: Set<String> = this.disabledHostTools,
    ) = copy(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, allowedApps, targetApps, directUrls, integrations)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        instruction: String = this.instruction,
        modelClientId: String = this.modelClientId,
        disabledHostTools: Set<String> = this.disabledHostTools,
        questionTimeoutMillis: Long = this.questionTimeoutMillis,
    ) = copy(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, allowedApps, targetApps, directUrls, integrations)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        instruction: String = this.instruction,
        modelClientId: String = this.modelClientId,
        disabledHostTools: Set<String> = this.disabledHostTools,
        limits: TaskLimits = this.limits,
    ) = copy(instruction, modelClientId, disabledHostTools, questionTimeoutMillis, limits,
        approvalTimeoutMillis, allowedApps, targetApps, directUrls, integrations)

    // Older limits-only clients destructured the fourth field as TaskLimits.
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    @JvmName("component4")
    fun limitsComponent(): TaskLimits = limits

    init {
        require(approvalTimeoutMillis > 0) { "The approval timeout must be positive" }
        require(questionTimeoutMillis > 0) { "The question timeout must be positive" }
    }
}

/** Model calls include retries. A null token budget, deadline or share size means unlimited. */
@Serializable
data class TaskLimits(
    val maxSteps: Int = 50,
    val maxTokens: Long? = null,
    val totalTimeoutMillis: Long? = null,
    val networkWaitTimeoutMillis: Long = 600_000,
    val maxSharedFileBytes: Long? = null,
    /**
     * Maximum milliseconds to wait for the User during a Sensitive Screen handoff.
     * Null means no handoff deadline. The deadline survives process restart and is
     * separate from [totalTimeoutMillis]. Expiry fails the Task with
     * [TaskResult.Failed.Reason.SensitiveHandoffExpired].
     */
    val sensitiveHandoffTimeoutMillis: Long? = null,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(maxSteps: Int = 50, maxTokens: Long? = null, totalTimeoutMillis: Long? = null,
        networkWaitTimeoutMillis: Long = 600_000, maxSharedFileBytes: Long? = null) :
        this(maxSteps, maxTokens, totalTimeoutMillis, networkWaitTimeoutMillis, maxSharedFileBytes, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        maxSteps: Int = this.maxSteps,
        maxTokens: Long? = this.maxTokens,
        totalTimeoutMillis: Long? = this.totalTimeoutMillis,
        networkWaitTimeoutMillis: Long = this.networkWaitTimeoutMillis,
        maxSharedFileBytes: Long? = this.maxSharedFileBytes,
    ) = TaskLimits(maxSteps, maxTokens, totalTimeoutMillis, networkWaitTimeoutMillis, maxSharedFileBytes,
        sensitiveHandoffTimeoutMillis)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(maxSteps: Int = 50, maxTokens: Long? = null, totalTimeoutMillis: Long? = null,
        networkWaitTimeoutMillis: Long = 600_000) :
        this(maxSteps, maxTokens, totalTimeoutMillis, networkWaitTimeoutMillis, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        maxSteps: Int = this.maxSteps,
        maxTokens: Long? = this.maxTokens,
        totalTimeoutMillis: Long? = this.totalTimeoutMillis,
        networkWaitTimeoutMillis: Long = this.networkWaitTimeoutMillis,
    ) = TaskLimits(maxSteps, maxTokens, totalTimeoutMillis, networkWaitTimeoutMillis, maxSharedFileBytes,
        sensitiveHandoffTimeoutMillis)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(maxSteps: Int = 50, maxTokens: Long? = null, totalTimeoutMillis: Long? = null) :
        this(maxSteps, maxTokens, totalTimeoutMillis, 600_000, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        maxSteps: Int = this.maxSteps,
        maxTokens: Long? = this.maxTokens,
        totalTimeoutMillis: Long? = this.totalTimeoutMillis,
    ) = TaskLimits(maxSteps, maxTokens, totalTimeoutMillis, networkWaitTimeoutMillis, maxSharedFileBytes,
        sensitiveHandoffTimeoutMillis)

    init {
        require(maxSteps > 0)
        require(maxTokens == null || maxTokens > 0)
        require(totalTimeoutMillis == null || totalTimeoutMillis > 0)
        require(networkWaitTimeoutMillis > 0)
        require(maxSharedFileBytes == null || maxSharedFileBytes >= 0)
        require(sensitiveHandoffTimeoutMillis == null || sensitiveHandoffTimeoutMillis > 0)
    }
}

@Serializable
data class TokenUsage(val inputTokens: Long, val outputTokens: Long)

@Serializable
sealed interface TaskResult {
    @Serializable
    @SerialName("limitReached")
    data object LimitReached : TaskResult

    @Serializable
    @SerialName("cancelled")
    data object Cancelled : TaskResult

    @Serializable
    @SerialName("completed")
    data class Completed(
        val text: String,
        val unconfirmedActions: List<String>,
        val fileIds: List<String>,
        val steps: Int,
        val usage: TokenUsage,
    ) : TaskResult

    @Serializable
    @SerialName("failed")
    data class Failed(val reason: Reason) : TaskResult {
        enum class Reason {
            ModelClientMissing, ModelClientFailure, RecordUnavailable, QuestionExpired, RecoveryUnavailable,
            SensitiveHandoffExpired,
        }
    }
}

enum class TaskPauseReason { NetworkTimeout }

sealed interface TaskEvent {
    /** One-based within the Task, or zero before the first model call. */
    val stepId: Int

    data class Snapshot(
        val step: Int,
        val text: String,
        val steps: List<TaskStep> = if (step == 0) emptyList() else listOf(TaskStep(step, text)),
        val pendingQuestion: UserQuestion? = null,
        val pendingApproval: ApprovalRequest? = null,
        val pendingNetworkWait: NetworkWait? = null,
        val pauseReason: TaskPauseReason? = null,
    ) : TaskEvent {
        @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
        constructor(
            step: Int,
            text: String,
            steps: List<TaskStep> = if (step == 0) emptyList() else listOf(TaskStep(step, text)),
            pendingQuestion: UserQuestion? = null,
            pendingApproval: ApprovalRequest? = null,
        ) : this(step, text, steps, pendingQuestion, pendingApproval, null, null)

        @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
        fun copy(
            step: Int = this.step,
            text: String = this.text,
            steps: List<TaskStep> = this.steps,
            pendingQuestion: UserQuestion? = this.pendingQuestion,
            pendingApproval: ApprovalRequest? = this.pendingApproval,
        ) = Snapshot(step, text, steps, pendingQuestion, pendingApproval, pendingNetworkWait, pauseReason)

        constructor(
            step: Int,
            text: String,
            steps: List<TaskStep> = if (step == 0) emptyList() else listOf(TaskStep(step, text)),
        ) : this(step, text, steps, null)

        @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
        constructor(
            step: Int,
            text: String,
            steps: List<TaskStep> = if (step == 0) emptyList() else listOf(TaskStep(step, text)),
            pendingQuestion: UserQuestion? = null,
        ) : this(step, text, steps, pendingQuestion, null)

        @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
        fun copy(
            step: Int = this.step,
            text: String = this.text,
            steps: List<TaskStep> = this.steps,
            pendingQuestion: UserQuestion? = this.pendingQuestion,
        ) = Snapshot(step, text, steps, pendingQuestion, pendingApproval)

        @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
        fun copy(step: Int = this.step, text: String = this.text, steps: List<TaskStep> = this.steps) =
            Snapshot(step, text, steps, pendingQuestion, pendingApproval)

        override val stepId: Int get() = step
        val pendingHostUi: HostUiRequest? get() = steps.lastOrNull()?.pendingHostUi
    }

    data class Step(val number: Int) : TaskEvent {
        override val stepId: Int get() = number
    }

    data class TextDelta(val text: String, override val stepId: Int = 1) : TaskEvent

    data class NetworkWaiting(val wait: NetworkWait, override val stepId: Int) : TaskEvent
    data class NetworkRestored(override val stepId: Int) : TaskEvent
    data class Paused(val reason: TaskPauseReason, override val stepId: Int) : TaskEvent
    data class Resumed(override val stepId: Int) : TaskEvent

    /** Events for the same call share this ID, including its eventual result. */
    interface Tool : TaskEvent {
        val toolCallId: String

        data class Call(override val stepId: Int, val call: ToolCall) : Tool {
            override val toolCallId: String get() = call.id
        }

        data class Result(override val stepId: Int, override val toolCallId: String, val result: ToolResult) : Tool
    }

    data class ApprovalRequested(val request: ApprovalRequest, override val stepId: Int) : Tool {
        override val toolCallId: String get() = request.toolCallId
    }

    data class ApprovalResolved(
        val requestId: String,
        val decision: ApprovalDecision,
        override val toolCallId: String,
        override val stepId: Int,
    ) : Tool

    data class HostUiRequested(val request: HostUiRequest, override val stepId: Int) : Tool {
        override val toolCallId: String get() = request.toolCallId
    }

    data class HostUiReturned(val request: HostUiRequest, override val stepId: Int) : Tool {
        override val toolCallId: String get() = request.toolCallId
    }

    data class QuestionAsked(val question: UserQuestion, override val stepId: Int) : Tool {
        override val toolCallId: String get() = question.toolCallId
    }

    data class QuestionAnswered(
        val answer: UserAnswer,
        override val toolCallId: String,
        override val stepId: Int,
    ) : Tool

    data class Finished(
        val result: TaskResult,
        override val stepId: Int = (result as? TaskResult.Completed)?.steps ?: 0,
    ) : TaskEvent
}

data class TaskState(
    val steps: List<TaskStep>,
    val result: TaskResult?,
    /** This handle was opened from an unfinished record with no live execution. */
    val isInterrupted: Boolean = false,
    val pendingQuestion: UserQuestion? = null,
    val isQueued: Boolean = false,
    val pendingApproval: ApprovalRequest? = null,
    val pendingNetworkWait: NetworkWait? = null,
    val pauseReason: TaskPauseReason? = null,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        steps: List<TaskStep>,
        result: TaskResult?,
        isInterrupted: Boolean = false,
        pendingQuestion: UserQuestion? = null,
        isQueued: Boolean = false,
        pendingApproval: ApprovalRequest? = null,
    ) : this(steps, result, isInterrupted, pendingQuestion, isQueued, pendingApproval, null, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
        isInterrupted: Boolean = this.isInterrupted,
        pendingQuestion: UserQuestion? = this.pendingQuestion,
        isQueued: Boolean = this.isQueued,
        pendingApproval: ApprovalRequest? = this.pendingApproval,
    ) = TaskState(steps, result, isInterrupted, pendingQuestion, isQueued, pendingApproval, pendingNetworkWait, pauseReason)

    constructor(steps: List<TaskStep>, result: TaskResult?, isInterrupted: Boolean = false) :
        this(steps, result, isInterrupted, null, false)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        steps: List<TaskStep>,
        result: TaskResult?,
        isInterrupted: Boolean = false,
        pendingQuestion: UserQuestion? = null,
        isQueued: Boolean = false,
    ) : this(steps, result, isInterrupted, pendingQuestion, isQueued, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
        isInterrupted: Boolean = this.isInterrupted,
        pendingQuestion: UserQuestion? = this.pendingQuestion,
        isQueued: Boolean = this.isQueued,
    ) = TaskState(steps, result, isInterrupted, pendingQuestion, isQueued, pendingApproval)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        steps: List<TaskStep>,
        result: TaskResult?,
        isInterrupted: Boolean = false,
        pendingQuestion: UserQuestion? = null,
    ) : this(steps, result, isInterrupted, pendingQuestion, false)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
        isInterrupted: Boolean = this.isInterrupted,
    ) = TaskState(steps, result, isInterrupted, pendingQuestion, isQueued, pendingApproval)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
        isInterrupted: Boolean = this.isInterrupted,
        pendingQuestion: UserQuestion? = this.pendingQuestion,
    ) = TaskState(steps, result, isInterrupted, pendingQuestion, isQueued, pendingApproval)

    val step: Int get() = steps.lastOrNull()?.stepId ?: 0
    val pendingHostUi: HostUiRequest? get() = steps.lastOrNull()?.pendingHostUi
    val text: String get() = steps.joinToString("") { it.text }
}

/** Step IDs are one-based within a Task. */
@Serializable
data class TaskStep(
    val stepId: Int,
    val text: String,
    val toolCallIds: List<String> = emptyList(),
    val userQuestions: List<UserQuestion> = emptyList(),
    val userAnswers: List<UserAnswer> = emptyList(),
    val exchanges: List<ToolExchange> = emptyList(),
    val summarized: Boolean = false,
    val pendingHostUi: HostUiRequest? = null,
) {
    /** Replies saved without a tool exchange, including those from a QuestionModelClient. */
    val remainingAnswers: List<UserAnswer>
        get() = userAnswers.filterNot { answer -> exchanges.any { it.userAnswer == answer } }

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        stepId: Int,
        text: String,
        toolCallIds: List<String> = emptyList(),
        exchanges: List<ToolExchange> = emptyList(),
        summarized: Boolean = false,
    ) : this(stepId, text, toolCallIds, emptyList(), emptyList(), exchanges, summarized, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        stepId: Int = this.stepId,
        text: String = this.text,
        toolCallIds: List<String> = this.toolCallIds,
        exchanges: List<ToolExchange> = this.exchanges,
        summarized: Boolean = this.summarized,
    ) = TaskStep(stepId, text, toolCallIds, userQuestions, userAnswers, exchanges, summarized, pendingHostUi)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    @JvmName("component5")
    fun summarizedComponent(): Boolean = summarized

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        stepId: Int,
        text: String,
        toolCallIds: List<String> = emptyList(),
        userQuestions: List<UserQuestion> = emptyList(),
        userAnswers: List<UserAnswer> = emptyList(),
    ) : this(stepId, text, toolCallIds, userQuestions, userAnswers, emptyList(), false)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        stepId: Int = this.stepId,
        text: String = this.text,
        toolCallIds: List<String> = this.toolCallIds,
        userQuestions: List<UserQuestion> = this.userQuestions,
        userAnswers: List<UserAnswer> = this.userAnswers,
    ) = TaskStep(stepId, text, toolCallIds, userQuestions, userAnswers, exchanges, summarized, pendingHostUi)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        stepId: Int, text: String, toolCallIds: List<String> = emptyList(),
        userQuestions: List<UserQuestion> = emptyList(), userAnswers: List<UserAnswer> = emptyList(),
        pendingHostUi: HostUiRequest? = null,
    ) : this(stepId, text, toolCallIds, userQuestions, userAnswers, emptyList(), false, pendingHostUi)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        stepId: Int = this.stepId, text: String = this.text, toolCallIds: List<String> = this.toolCallIds,
        userQuestions: List<UserQuestion> = this.userQuestions, userAnswers: List<UserAnswer> = this.userAnswers,
        pendingHostUi: HostUiRequest? = this.pendingHostUi,
    ) = TaskStep(stepId, text, toolCallIds, userQuestions, userAnswers, exchanges, summarized, pendingHostUi)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    @JvmName("component6")
    fun pendingHostUiComponent(): HostUiRequest? = pendingHostUi

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        stepId: Int,
        text: String,
        toolCallIds: List<String> = emptyList(),
        userQuestions: List<UserQuestion> = emptyList(),
        userAnswers: List<UserAnswer> = emptyList(),
        exchanges: List<ToolExchange> = emptyList(),
        summarized: Boolean = false,
    ) : this(stepId, text, toolCallIds, userQuestions, userAnswers, exchanges, summarized, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        stepId: Int = this.stepId,
        text: String = this.text,
        toolCallIds: List<String> = this.toolCallIds,
        userQuestions: List<UserQuestion> = this.userQuestions,
        userAnswers: List<UserAnswer> = this.userAnswers,
        exchanges: List<ToolExchange> = this.exchanges,
        summarized: Boolean = this.summarized,
    ) = TaskStep(stepId, text, toolCallIds, userQuestions, userAnswers, exchanges, summarized, pendingHostUi)

    constructor(stepId: Int, text: String, toolCallIds: List<String> = emptyList()) :
        this(stepId, text, toolCallIds, emptyList(), emptyList())

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(stepId: Int = this.stepId, text: String = this.text, toolCallIds: List<String> = this.toolCallIds) =
        TaskStep(stepId, text, toolCallIds, userQuestions, userAnswers, exchanges, summarized, pendingHostUi)
}

internal fun List<TaskStep>.clearHostUi(): List<TaskStep> =
    if (lastOrNull()?.pendingHostUi == null) this else dropLast(1) + last().copy(pendingHostUi = null)

@Serializable
data class TaskRecord(
    val id: String,
    val request: TaskRequest,
    val steps: List<TaskStep> = emptyList(),
    val result: TaskResult? = null,
    val pendingQuestion: UserQuestion? = null,
    /** Relative order while queued. Gaps remain when earlier Tasks leave the queue. */
    val queueOrder: Long? = null,
    val conversationId: String = id,
    val previousTaskId: String? = null,
    val pendingApproval: ApprovalRequest? = null,
    val pendingNetworkWait: NetworkWait? = null,
    val networkCheckpoint: NetworkCheckpoint? = null,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        id: String,
        request: TaskRequest,
        steps: List<TaskStep> = emptyList(),
        result: TaskResult? = null,
        pendingQuestion: UserQuestion? = null,
        queueOrder: Long? = null,
        conversationId: String = id,
        previousTaskId: String? = null,
        pendingApproval: ApprovalRequest? = null,
    ) : this(id, request, steps, result, pendingQuestion, queueOrder, conversationId, previousTaskId, pendingApproval, null, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        id: String = this.id,
        request: TaskRequest = this.request,
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
        pendingQuestion: UserQuestion? = this.pendingQuestion,
        queueOrder: Long? = this.queueOrder,
        conversationId: String = this.conversationId,
        previousTaskId: String? = this.previousTaskId,
        pendingApproval: ApprovalRequest? = this.pendingApproval,
    ) = TaskRecord(
        id, request, steps, result, pendingQuestion, queueOrder, conversationId, previousTaskId,
        pendingApproval, pendingNetworkWait, networkCheckpoint,
    )

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        id: String,
        request: TaskRequest,
        steps: List<TaskStep> = emptyList(),
        result: TaskResult? = null,
        pendingQuestion: UserQuestion? = null,
        queueOrder: Long? = null,
        pendingApproval: ApprovalRequest? = null,
    ) : this(id, request, steps, result, pendingQuestion, queueOrder, id, null, pendingApproval)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        id: String = this.id,
        request: TaskRequest = this.request,
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
        pendingQuestion: UserQuestion? = this.pendingQuestion,
        queueOrder: Long? = this.queueOrder,
        pendingApproval: ApprovalRequest? = this.pendingApproval,
    ) = TaskRecord(id, request, steps, result, pendingQuestion, queueOrder, conversationId, previousTaskId, pendingApproval)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    @JvmName("component7")
    fun pendingApprovalComponent(): ApprovalRequest? = pendingApproval

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        id: String,
        request: TaskRequest,
        steps: List<TaskStep> = emptyList(),
        result: TaskResult? = null,
        conversationId: String = id,
        previousTaskId: String? = null,
    ) : this(id, request, steps, result, null, null, conversationId, previousTaskId)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        id: String = this.id,
        request: TaskRequest = this.request,
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
        conversationId: String = this.conversationId,
        previousTaskId: String? = this.previousTaskId,
    ) = TaskRecord(id, request, steps, result, pendingQuestion, queueOrder, conversationId, previousTaskId, pendingApproval)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    @JvmName("component5")
    fun conversationIdComponent(): String = conversationId

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    @JvmName("component6")
    fun previousTaskIdComponent(): String? = previousTaskId

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        id: String,
        request: TaskRequest,
        steps: List<TaskStep> = emptyList(),
        result: TaskResult? = null,
        pendingQuestion: UserQuestion? = null,
        queueOrder: Long? = null,
    ) : this(id, request, steps, result, pendingQuestion, queueOrder, id, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        id: String = this.id,
        request: TaskRequest = this.request,
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
        pendingQuestion: UserQuestion? = this.pendingQuestion,
        queueOrder: Long? = this.queueOrder,
    ) = TaskRecord(id, request, steps, result, pendingQuestion, queueOrder, conversationId, previousTaskId, pendingApproval)

    val isQueued: Boolean get() = queueOrder != null
    val pendingHostUi: HostUiRequest? get() = steps.lastOrNull()?.pendingHostUi
    val pauseReason: TaskPauseReason?
        get() = if (result == null && networkCheckpoint != null) TaskPauseReason.NetworkTimeout else null

    constructor(id: String, request: TaskRequest, steps: List<TaskStep> = emptyList(), result: TaskResult? = null) :
        this(id, request, steps, result, null, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        id: String,
        request: TaskRequest,
        steps: List<TaskStep> = emptyList(),
        result: TaskResult? = null,
        pendingQuestion: UserQuestion? = null,
    ) : this(id, request, steps, result, pendingQuestion, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        id: String = this.id,
        request: TaskRequest = this.request,
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
    ) = TaskRecord(id, request, steps, result, pendingQuestion, queueOrder, conversationId, previousTaskId, pendingApproval)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        id: String = this.id,
        request: TaskRequest = this.request,
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
        pendingQuestion: UserQuestion? = this.pendingQuestion,
    ) = TaskRecord(id, request, steps, result, pendingQuestion, queueOrder, conversationId, previousTaskId, pendingApproval)
}

class TaskHandle internal constructor(
    internal val initial: TaskRecord,
    private val records: TaskRecords? = null,
    checkpoint: TaskCheckpoint = TaskCheckpoint(),
    internal val recovering: Boolean = false,
) {
    internal val authorizations get() = checkNotNull(records).authorizations
    val id: String = initial.id
    val conversationId: String = initial.conversationId
    val previousTaskId: String? = initial.previousTaskId
    val instruction: String = initial.request.instruction

    internal suspend fun conversation(): List<ConversationTurn> {
        val turns = mutableListOf<ConversationTurn>()
        val seen = mutableSetOf(id)
        var previous = initial.previousTaskId
        while (previous != null) {
            check(seen.add(previous))
            val record = checkNotNull(records?.read(previous))
            check(record.conversationId == conversationId && record.result != null)
            turns += ConversationTurn(record.id, record.request.instruction, record.steps, record.request.externalData)
            previous = record.previousTaskId
        }
        return turns.asReversed()
    }

    internal val trace = TaskTrace(id, records?.traces, recovering)
    internal var checkpoint = checkpoint
        private set
    private val result = CompletableDeferred<TaskResult>().apply { initial.result?.let { complete(it) } }
    private var current = TaskState(
        if (initial.result == null) initial.steps else initial.steps.clearHostUi(), initial.result,
        isInterrupted = records == null && initial.result == null,
        pendingQuestion = initial.pendingQuestion.takeIf { initial.result == null },
        isQueued = initial.result == null && (records != null || initial.isQueued),
        pendingApproval = initial.pendingApproval.takeIf { initial.result == null },
        pendingNetworkWait = initial.pendingNetworkWait.takeIf { initial.result == null },
        pauseReason = initial.pauseReason.takeIf { records == null && initial.result == null },
    )
    private val latest = MutableStateFlow(current)
    private val observers = mutableSetOf<Channel<TaskEvent>>()

    private val mutations = Mutex()
    private val generatedFiles = checkpoint.generatedFiles.toMutableList()
    private lateinit var execution: Job
    private var waitingAnswer: WaitingAnswer? = null

    private class WaitingAnswer(val owner: Job, val deadline: TimeMark?, val onTarget: Boolean) {
        val reply = CompletableDeferred<UserAnswer>()
    }

    /** Latest progress and result, even if no screen was collecting. */
    val state: StateFlow<TaskState> = latest.asStateFlow()

    /** Live events include a replacement snapshot when a partial response is discarded. */
    val events: Flow<TaskEvent> = updates(includeSnapshot = false)

    /** Start with the current step and text, then follow changes without a subscription gap. */
    fun observe(): Flow<TaskEvent> = updates(includeSnapshot = true)

    /** Only live or finished Tasks can produce a result. Check state before waiting on a saved Task. */
    suspend fun awaitResult(): TaskResult {
        check(!state.value.isInterrupted) { "An interrupted Task has no result" }
        return result.await()
    }

    // The loop dispatches serially. JSON object equality ignores key order and whitespace.
    internal val rejectedCalls = mutableSetOf<Pair<String, JsonObject>>()
    internal val declinedHandoffs = mutableMapOf<String, UrlStatus>()
    internal val rejectedDocumentGrants = mutableSetOf<String>()

    private class WaitingApproval(
        val owner: Job,
        val request: ApprovalRequest,
        val deadline: TimeMark?,
        val entry: HostTools.Entry,
        val stillRegistered: () -> Boolean,
    ) {
        val reply = CompletableDeferred<ApprovalDecision>()
    }

    private var waitingApproval: WaitingApproval? = null

    suspend fun respond(requestId: String, decision: ApprovalDecision): AnswerResult = mutate {
        val request = current.pendingApproval
        val wait = waitingApproval
        if (request == null || request.id != requestId || wait == null ||
            !execution.isActive || !wait.owner.isActive || wait.deadline?.hasPassedNow() == true
        ) {
            return@mutate AnswerResult.NoLongerPending
        }
        require(decision !is ApprovalDecision.Allow || decision.scope <= request.maximum)
        if (!wait.stillRegistered()) {
            resolve(wait, ApprovalDecision.Reject)
            return@mutate AnswerResult.NoLongerPending
        }
        resolve(wait, decision)
        AnswerResult.Applied
    }

    private suspend fun resolve(wait: WaitingApproval, decision: ApprovalDecision, expired: Boolean = false) {
        val request = wait.request
        val resolved = TaskEvent.ApprovalResolved(request.id, decision, request.toolCallId, current.step)
        val rejection = if (decision == ApprovalDecision.Reject) {
            // The rejection is the call's final outcome. Commit it with removal of the wait
            // so a process stopped by an ApprovalResolved observer cannot ask again.
            ToolExchange(checkpoint.calls.first(), ToolResult(error = "Rejected", rejected = true))
        } else null
        val answered = if (rejection == null) current else updateStep(current.step) {
            copy(exchanges = exchanges + rejection)
        }
        val next = answered.copy(pendingApproval = null)
        save(next, if (rejection == null) checkpoint else afterTool(request.toolCallId))
        waitingApproval = null
        if (decision is ApprovalDecision.Allow) {
            try {
                authorizations.remember(request, decision.scope, id, wait.entry)
            } catch (error: Exception) {
                wait.reply.completeExceptionally(error)
                throw error
            }
        }
        trace.approvalResolved(decision, expired)
        val result = rejection?.let {
            trace.toolFinished(it.result)
            TaskEvent.Tool.Result(current.step, request.toolCallId, it.result)
        }
        deliver(next, resolved, result)
        wait.reply.complete(decision)
    }

    internal suspend fun requestApproval(
        call: ToolCall,
        message: String,
        entry: HostTools.Entry,
        stillRegistered: () -> Boolean,
    ): ApprovalDecision {
        val owner = currentCoroutineContext().job
        val wait = mutate {
            execution.ensureActive()
            check(current.result == null && waitingApproval == null && waitingAnswer == null)
            val timeout = initial.request.approvalTimeoutMillis
            val now = System.currentTimeMillis()
            val expiresAt = if (now > Long.MAX_VALUE - timeout) Long.MAX_VALUE else now + timeout
            val deadline = if (timeout == Long.MAX_VALUE) null else TimeSource.Monotonic.markNow() + timeout.milliseconds
            val request = ApprovalRequest(
                UUID.randomUUID().toString(), call.id, call.name, message, entry.approval.maximum, expiresAt,
            )
            persist(current.copy(pendingApproval = request), TaskEvent.ApprovalRequested(request, current.step))
            WaitingApproval(owner, request, deadline, entry, stillRegistered).also { waitingApproval = it }
        }
        val deadline = wait.deadline ?: return wait.reply.await()
        return withTimeoutOrNull(-deadline.elapsedNow()) { wait.reply.await() } ?: mutate {
            // A reply accepted before expiry may still have been saving when the timer fired.
            if (wait.reply.isCompleted) return@mutate wait.reply.await()
            if (waitingApproval !== wait) throw CancellationException("The Task has finished")
            resolve(wait, ApprovalDecision.Reject, expired = true)
            ApprovalDecision.Reject
        }
    }

    /** Accept one nonblank reply to the current live question. */
    suspend fun answer(questionId: String, text: String): AnswerResult = answer(questionId, text, onTarget = false)

    private suspend fun answer(questionId: String, text: String, onTarget: Boolean): AnswerResult = mutate {
        val question = current.pendingQuestion
        val wait = waitingAnswer
        // Cancellation closes the wait even while the model is still unwinding.
        if (wait == null || question == null || question.id != questionId || wait.onTarget != onTarget ||
            !execution.isActive || !wait.owner.isActive || wait.deadline?.hasPassedNow() == true
        ) {
            return@mutate AnswerResult.NoLongerPending
        }
        require(text.isNotBlank()) { "The answer must not be blank" }
        val answer = UserAnswer(questionId, text)
        val next = updateStep(current.step) { copy(userAnswers = userAnswers + answer) }
        persist(next.copy(pendingQuestion = null), TaskEvent.QuestionAnswered(answer, question.toolCallId, current.step))
        waitingAnswer = null
        wait.reply.complete(answer)
        AnswerResult.Applied
    }

    internal suspend fun askUser(prompt: String, call: ToolCall? = null): UserAnswer {
        val (_, wait) = beginQuestion(prompt, call?.id ?: UUID.randomUUID().toString(), call, onTarget = false)
        val deadline = wait.deadline ?: return wait.reply.await()
        return withTimeoutOrNull(-deadline.elapsedNow()) { wait.reply.await() } ?: withMutationLock {
            // An answer may have won before the deadline and still been saving when the timer fired.
            if (wait.reply.isCompleted) wait.reply.await() else throw QuestionExpired()
        }
    }

    @JvmSynthetic
    internal suspend fun askOnTarget(
        prompt: String,
        toolCallId: String,
        present: suspend (UserQuestion) -> String?,
    ): UserAnswer? {
        val (question, wait) = beginQuestion(prompt, toolCallId, null, onTarget = true)
        val deadline = wait.deadline
        val reply = if (deadline == null) present(question)
            else withTimeoutOrNull(-deadline.elapsedNow()) { present(question) }
        if (reply != null && answer(question.id, reply, onTarget = true) == AnswerResult.Applied) {
            return wait.reply.await()
        }
        mutate {
            if (waitingAnswer === wait) {
                val next = current.copy(pendingQuestion = null)
                persist(next, next.snapshot())
                trace.answered()
                waitingAnswer = null
            }
        }
        return null
    }

    private suspend fun beginQuestion(
        prompt: String,
        toolCallId: String,
        call: ToolCall?,
        onTarget: Boolean,
    ): Pair<UserQuestion, WaitingAnswer> {
        require(prompt.isNotBlank()) { "The question must not be blank" }
        // The total timeout can cancel this scope before the queue's execution has unwound.
        val owner = currentCoroutineContext().job
        return mutate {
            execution.ensureActive()
            check(current.result == null && waitingAnswer == null)
            val timeout = initial.request.questionTimeoutMillis
            val now = System.currentTimeMillis()
            val expiresAt = if (now > Long.MAX_VALUE - timeout) Long.MAX_VALUE else now + timeout
            val question = UserQuestion(
                UUID.randomUUID().toString(), prompt, toolCallId, expiresAt,
            )
            val deadline = if (timeout == Long.MAX_VALUE) null else TimeSource.Monotonic.markNow() + timeout.milliseconds
            val pending = WaitingAnswer(owner, deadline, onTarget)
            val event = TaskEvent.QuestionAsked(question, current.step)
            val next = updateStep(current.step) {
                val calls = if (toolCallId in toolCallIds) toolCallIds else toolCallIds + toolCallId
                copy(toolCallIds = calls, userQuestions = userQuestions + question)
            }
            // Publish both events against the same saved waiting state.
            val waiting = next.copy(pendingQuestion = question)
            if (call == null) {
                persist(waiting, event)
            } else {
                persist(waiting, TaskEvent.Tool.Call(current.step, call), event)
            }
            waitingAnswer = pending
            question to pending
        }
    }

    private fun updates(includeSnapshot: Boolean) = flow {
        val inbox = Channel<TaskEvent>(Channel.UNLIMITED)
        synchronized(observers) {
            if (includeSnapshot) {
                inbox.trySend(
                    current.snapshot(),
                )
            }
            val end = current.result
            if (end == null && !current.isInterrupted) {
                observers.add(inbox)
            } else {
                if (includeSnapshot && end != null) inbox.trySend(TaskEvent.Finished(end, current.step))
                inbox.close()
            }
        }
        try {
            emitAll(inbox)
        } finally {
            synchronized(observers) { observers.remove(inbox) }
        }
    }

    internal fun started(execution: Job) {
        this.execution = execution
        synchronized(observers) { current = current.copy(isQueued = false) }
        latest.value = current
    }

    // Bind text deltas to the model loop's active step.
    internal suspend fun publish(
        update: TaskEvent,
        exchange: ToolExchange? = null,
        sensitiveHandoff: SensitiveHandoffPending? = null,
    ) = mutate {
        execution.ensureActive()
        if (current.result != null) throw CancellationException("The Task has finished")
        val event = if (update is TaskEvent.TextDelta) update.copy(stepId = current.step) else update
        // Dispatch returns the same result to the model loop after resolve has published it.
        if (event is TaskEvent.Tool.Result && event.result.rejected && exchange != null &&
            current.steps.last().exchanges.lastOrNull() == exchange
        ) return@mutate
        val next = when (event) {
            is TaskEvent.Step -> current.copy(steps = current.steps + TaskStep(event.stepId, ""))
            is TaskEvent.TextDelta -> updateStep(event.stepId) { copy(text = text + event.text) }
            is TaskEvent.NetworkWaiting -> current.copy(pendingNetworkWait = event.wait)
            is TaskEvent.NetworkRestored -> current.copy(pendingNetworkWait = null)
            is TaskEvent.HostUiRequested -> updateStep(event.stepId) {
                check(pendingHostUi == null)
                copy(pendingHostUi = event.request)
            }
            is TaskEvent.HostUiReturned -> updateStep(event.stepId) {
                check(pendingHostUi == event.request)
                copy(pendingHostUi = null)
            }
            is TaskEvent.Tool -> updateStep(event.stepId) {
                when (event) {
                    is TaskEvent.Tool.Call -> {
                        if (event.toolCallId in toolCallIds) this else copy(toolCallIds = toolCallIds + event.toolCallId)
                    }
                    is TaskEvent.Tool.Result -> {
                        copy(exchanges = exchanges + checkNotNull(exchange), pendingHostUi = null)
                    }
                    else -> this
                }
            }
            is TaskEvent.Finished -> error("Finish the Task through finish()")
            is TaskEvent.Snapshot -> error("Snapshots are created on subscription")
            is TaskEvent.Paused, is TaskEvent.Resumed -> error("Only the queue controls paused Tasks")
        }
        val progress = if (sensitiveHandoff != null) {
            check(event is TaskEvent.HostUiRequested && event.toolCallId == sensitiveHandoff.toolCallId)
            authorizations.persistTaskTargetGrants(id, sensitiveHandoff.targetPackage)
            checkpoint.copy(sensitiveHandoff = sensitiveHandoff)
        } else if (event is TaskEvent.Tool.Result) {
            afterTool(event.toolCallId)
        } else checkpoint
        persist(next, event, progress = progress)
    }

    private fun afterTool(callId: String): TaskCheckpoint {
        check(checkpoint.calls.first().id == callId)
        return checkpoint.copy(
            calls = checkpoint.calls.drop(1), handlerStarted = false, renewApproval = false,
            generatedFiles = synchronized(generatedFiles) { generatedFiles.toList() },
            handoffLaunched = false, sensitiveHandoff = null,
        )
    }

    internal suspend fun saveModelResponse(step: Int, calls: List<ToolCall>, usage: TokenUsage, total: TokenUsage) =
        mutate {
            execution.ensureActive()
            save(current, checkpoint.copy(
                calls = calls, modelStep = step, usage = total, lastUsage = usage, completed = calls.isEmpty(), partialRetries = 0,
                retryNotBeforeEpochMillis = null, retryDeclined = false,
            ))
        }

    internal suspend fun abandonModelResponse(
        step: Int, retries: Int, total: TokenUsage, previousUsage: TokenUsage,
        partial: PartialModelResponseException? = null, retryDelayMillis: Long? = null,
    ) = mutate {
        // Commit the retry decision and its cost before observers can see the replacement snapshot.
        discardPartialText(checkpoint.copy(
            modelStep = step, partialRetries = retries, usage = total, lastUsage = previousUsage,
            retryNotBeforeEpochMillis = retryDelayMillis?.let { deadlineAfter(System.currentTimeMillis(), it) },
            retryDeclined = partial != null && retryDelayMillis == null,
        ), partial)
    }

    internal suspend fun markHandlerStarted(call: ToolCall) = mutate {
        execution.ensureActive()
        check(checkpoint.calls.first() == call && !checkpoint.handlerStarted)
        save(current, checkpoint.copy(handlerStarted = true))
    }

    // Bound to the monotonic timer of this execution by Inquiry.runTask.
    internal var remainingRunTime: (() -> Long?)? = null

    /** The handoff completed and was verified; later saves carry no sensitive pending state. */
    internal suspend fun clearSensitiveHandoff() = mutate {
        if (checkpoint.sensitiveHandoff != null) {
            save(current, checkpoint.copy(sensitiveHandoff = null))
        }
    }

    internal suspend fun finish(result: TaskResult) = mutate {
        if (current.result != null) return@mutate
        val terminal = current.terminal(result)
        persist(terminal, TaskEvent.Finished(result, current.step))
        waitingAnswer = null
        waitingApproval = null
    }

    // Once a transition starts, finish publishing it even if the calling screen goes away.
    private suspend fun <T> mutate(change: suspend () -> T): T =
        withMutationLock {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { change() }.also { currentCoroutineContext().ensureActive() }
        }

    // The holder must not need the caller's thread, such as a busy Android Main, to release the lock.
    private suspend fun <T> withMutationLock(action: suspend () -> T): T =
        withContext(Dispatchers.IO) { mutations.withLock { action() } }

    private suspend fun persist(
        next: TaskState,
        event: TaskEvent,
        following: TaskEvent? = null,
        progress: TaskCheckpoint = checkpoint,
    ) {
        save(next, progress)
        if (next.result != null) authorizations.endTask(id)
        when (val change = following ?: event) {
            is TaskEvent.QuestionAsked -> trace.question(change.toolCallId)
            is TaskEvent.QuestionAnswered -> trace.answered()
            is TaskEvent.ApprovalRequested -> trace.waitForUser(WaitReason.Approval, change.toolCallId)
            is TaskEvent.HostUiRequested -> {
                val reason = when (change.request.kind) {
                    HostUiKind.Foreground -> WaitReason.HostUi
                    HostUiKind.AppSelection -> WaitReason.AppSelection
                    HostUiKind.TargetAppGrant, HostUiKind.UiOperationGrant -> WaitReason.TargetAppGrant
                    HostUiKind.ScreenTakeover -> WaitReason.ScreenTakeover
                    HostUiKind.DataTransferApproval -> WaitReason.Approval
                    HostUiKind.FileSelection -> WaitReason.FileSelection
                    HostUiKind.SensitiveScreen -> WaitReason.SensitiveScreen
                    HostUiKind.UiOperationConsent -> WaitReason.Approval
                    HostUiKind.UiOperationPaused -> WaitReason.HostUi
                    // The Question events track this wait in the Trace.
                    HostUiKind.UiOperationQuestion -> null
                }
                if (reason != null) trace.waitForUser(reason, change.toolCallId)
            }
            is TaskEvent.HostUiReturned -> if (change.request.kind != HostUiKind.UiOperationQuestion) trace.answered()
            is TaskEvent.Tool.Result -> trace.toolFinished(change.result)
            is TaskEvent.Finished -> if (current.pauseReason != null) {
                checkNotNull(records).traces.finishSaved(id, change.result)
            } else {
                trace.finish(change.result)
            }
            is TaskEvent.NetworkWaiting -> trace.waitForNetwork()
            is TaskEvent.NetworkRestored -> trace.answered()
            else -> Unit
        }
        deliver(next, event, following)
    }

    private suspend fun save(next: TaskState, progress: TaskCheckpoint = checkpoint, network: NetworkCheckpoint? = null) {
        val record = initial.copy(
            steps = next.steps, result = next.result,
            pendingQuestion = next.pendingQuestion, pendingApproval = next.pendingApproval,
            queueOrder = null, pendingNetworkWait = next.pendingNetworkWait, networkCheckpoint = network,
        )
        val remaining = remainingRunTime?.invoke()
        val updated = when {
            // A network timeout parks the Task and releases the queue. Only its unspent
            // budget carries forward, with a fresh deadline once execution starts again.
            network != null -> progress.copy(remainingRunMillis = network.remainingRunMillis, runDeadlineEpochMillis = null)
            remaining != null -> progress.copy(
                remainingRunMillis = remaining,
                runDeadlineEpochMillis = progress.runDeadlineEpochMillis
                    ?: deadlineAfter(System.currentTimeMillis(), remaining),
            )
            else -> progress
        }
        checkNotNull(records).save(record, if (next.result == null) updated else null)
        checkpoint = updated
    }

    // A streamed prefix was visible before the client reported a broken response.
    // Keep the attempt's step ID but replace its text for both live and future observers.
    internal suspend fun discardPartialText() = mutate { discardPartialText(checkpoint) }

    private suspend fun discardPartialText(progress: TaskCheckpoint, partial: PartialModelResponseException? = null) {
        execution.ensureActive()
        val replace = current.steps.last().text.isNotEmpty()
        val next = if (replace) updateStep(current.step) { copy(text = "") } else current
        if (replace || progress != checkpoint) save(next, progress)
        if (partial != null) trace.partial(progress.retryNotBeforeEpochMillis != null, partial.usage)
        if (replace) deliver(next, next.snapshot())
    }

    private fun updateStep(id: Int, change: TaskStep.() -> TaskStep): TaskState {
        val step = current.steps.last()
        check(step.stepId == id)
        return current.copy(steps = current.steps.dropLast(1) + step.change())
    }

    internal suspend fun recordFailed() = mutate {
        if (current.result != null) return@mutate
        val failure = TaskResult.Failed(TaskResult.Failed.Reason.RecordUnavailable)
        trace.finish(failure)
        waitingAnswer = null
        waitingApproval = null
        authorizations.endTask(id)
        val terminal = current.terminal(failure)
        deliver(terminal, TaskEvent.Finished(failure, current.step))
    }

    private fun deliver(next: TaskState, event: TaskEvent, following: TaskEvent? = null) {
        val subscribers = synchronized(observers) {
            current = next
            observers.toList()
        }
        // Resume collectors outside the lock. A slow or cancelled screen cannot stall the Task.
        latest.value = next
        for (subscriber in subscribers) {
            subscriber.trySend(event)
            if (following != null) subscriber.trySend(following)
            if (event is TaskEvent.Finished) subscriber.close()
        }
        if (event is TaskEvent.Finished) result.complete(event.result)
    }

    internal fun completed(usage: TokenUsage): TaskResult.Completed {
        val snapshot = state.value
        val actions = List(checkpoint.urlHandoffs) { OPEN_URL } + checkpoint.handoffActions
        return TaskResult.Completed(snapshot.text, actions, fileIds(), snapshot.step, usage)
    }

    internal fun fileIds(): List<String> = synchronized(generatedFiles) { generatedFiles.toList() }

    internal suspend fun park(checkpoint: NetworkCheckpoint) = mutate {
        val reason = TaskPauseReason.NetworkTimeout
        val paused = current.copy(pendingNetworkWait = null, pauseReason = reason)
        save(paused, network = checkpoint)
        authorizations.endTask(id)
        trace.park()
        deliver(paused, TaskEvent.Paused(reason, paused.step))
    }

    internal suspend fun resumed(queued: Boolean) = mutate {
        val next = current.copy(isInterrupted = false, isQueued = queued, pauseReason = null, pendingNetworkWait = null)
        deliver(next, TaskEvent.Resumed(next.step))
    }

    internal suspend fun lockHandoffTarget(action: String, target: UrlTarget) = mutate {
        val locked = checkpoint.targetFor(action)
        check(locked == null || locked == target)
        if (locked == null) {
            save(current, checkpoint.copy(handoffTargets = checkpoint.handoffTargets + (action to target)))
        }
    }

    internal suspend fun rejectTransfer(key: String) = mutate {
        save(current, checkpoint.copy(rejectedTransfers = checkpoint.rejectedTransfers + key))
    }

    internal suspend fun handoffLaunched(action: String) = mutate {
        check(checkpoint.handlerStarted && checkpoint.calls.first().name == action && !checkpoint.handoffLaunched)
        save(current, checkpoint.copy(handoffActions = checkpoint.handoffActions + action, handoffLaunched = true))
    }

    internal suspend fun lockDocumentTarget(action: String, target: UrlTarget) = mutate {
        val previous = checkpoint.documentTargets[action]
        check(previous == null || previous == target)
        if (previous == null) {
            save(current, checkpoint.copy(documentTargets = checkpoint.documentTargets + (action to target)))
        }
    }

    internal fun fileCreated(id: String) {
        synchronized(generatedFiles) { generatedFiles.add(id) }
    }
}

private fun TaskState.snapshot() = TaskEvent.Snapshot(
    step, text, steps, pendingQuestion, pendingApproval, pendingNetworkWait, pauseReason,
)

private fun TaskState.terminal(result: TaskResult) = copy(
    steps = steps.clearHostUi(), result = result, pendingQuestion = null, isQueued = false,
    pendingApproval = null, pendingNetworkWait = null, pauseReason = null,
)
