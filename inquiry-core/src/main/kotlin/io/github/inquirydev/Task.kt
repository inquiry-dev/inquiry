package io.github.inquirydev

import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
    val approvalTimeoutMillis: Long = Long.MAX_VALUE,
) {
    // Preserve the original constructors and copy defaults for already compiled callers.
    @JvmOverloads
    constructor(instruction: String, modelClientId: String, disabledHostTools: Set<String> = emptySet()) :
        this(instruction, modelClientId, disabledHostTools, Long.MAX_VALUE)

    constructor(instruction: String, modelClientId: String, questionTimeoutMillis: Long) :
        this(instruction, modelClientId, emptySet(), questionTimeoutMillis)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        instruction: String = this.instruction,
        modelClientId: String = this.modelClientId,
        disabledHostTools: Set<String> = this.disabledHostTools,
    ) = TaskRequest(instruction, modelClientId, disabledHostTools, questionTimeoutMillis)

    init {
        require(approvalTimeoutMillis > 0) { "The approval timeout must be positive" }
        require(questionTimeoutMillis > 0) { "The question timeout must be positive" }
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
        enum class Reason { ModelClientMissing, ModelClientFailure, RecordUnavailable, QuestionExpired }
    }
}

sealed interface TaskEvent {
    /** One-based within the Task, or zero before the first model call. */
    val stepId: Int

    data class Snapshot(
        val step: Int,
        val text: String,
        val steps: List<TaskStep> = if (step == 0) emptyList() else listOf(TaskStep(step, text)),
        val pendingQuestion: UserQuestion? = null,
        val pendingApproval: ApprovalRequest? = null,
    ) : TaskEvent {
        constructor(
            step: Int,
            text: String,
            steps: List<TaskStep> = if (step == 0) emptyList() else listOf(TaskStep(step, text)),
        ) : this(step, text, steps, null)

        @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
        fun copy(step: Int = this.step, text: String = this.text, steps: List<TaskStep> = this.steps) =
            Snapshot(step, text, steps, pendingQuestion)

        override val stepId: Int get() = step
    }

    data class Step(val number: Int) : TaskEvent {
        override val stepId: Int get() = number
    }

    data class TextDelta(val text: String, override val stepId: Int = 1) : TaskEvent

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
    val pendingApproval: ApprovalRequest? = null,
) {
    constructor(steps: List<TaskStep>, result: TaskResult?, isInterrupted: Boolean = false) :
        this(steps, result, isInterrupted, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
        isInterrupted: Boolean = this.isInterrupted,
    ) = TaskState(steps, result, isInterrupted, pendingQuestion)

    val step: Int get() = steps.lastOrNull()?.stepId ?: 0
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
) {
    constructor(stepId: Int, text: String, toolCallIds: List<String> = emptyList()) :
        this(stepId, text, toolCallIds, emptyList(), emptyList())

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(stepId: Int = this.stepId, text: String = this.text, toolCallIds: List<String> = this.toolCallIds) =
        TaskStep(stepId, text, toolCallIds, userQuestions, userAnswers)
}

@Serializable
data class TaskRecord(
    val id: String,
    val request: TaskRequest,
    val steps: List<TaskStep> = emptyList(),
    val result: TaskResult? = null,
    val pendingQuestion: UserQuestion? = null,
    val pendingApproval: ApprovalRequest? = null,
) {
    constructor(id: String, request: TaskRequest, steps: List<TaskStep> = emptyList(), result: TaskResult? = null) :
        this(id, request, steps, result, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        id: String = this.id,
        request: TaskRequest = this.request,
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
    ) = TaskRecord(id, request, steps, result, pendingQuestion)
}

class TaskHandle internal constructor(
    private val initial: TaskRecord,
    private val records: TaskRecords? = null,
    internal val authorizations: Authorizations = Authorizations(null),
) {
    val id: String = initial.id
    private val result = CompletableDeferred<TaskResult>().apply { initial.result?.let { complete(it) } }
    private var current = TaskState(
        initial.steps, initial.result, records == null && initial.result == null, initial.pendingQuestion, initial.pendingApproval,
    )
    private val latest = MutableStateFlow(current)
    private val observers = mutableSetOf<Channel<TaskEvent>>()
    private val mutations = Mutex()
    private var waitingAnswer: WaitingAnswer? = null

    private class WaitingAnswer(val deadline: TimeMark?) {
        val reply = CompletableDeferred<UserAnswer>()
    }

    /** Latest progress and result, even if no screen was collecting. */
    val state: StateFlow<TaskState> = latest.asStateFlow()

    /** Live events only. Collection ends when the Task finishes. */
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

    private class WaitingApproval(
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
        if (request == null || request.id != requestId || wait == null || wait.deadline?.hasPassedNow() == true) {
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

    private suspend fun resolve(wait: WaitingApproval, decision: ApprovalDecision) {
        val request = wait.request
        persist(
            current.copy(pendingApproval = null),
            TaskEvent.ApprovalResolved(request.id, decision, request.toolCallId, current.step),
        )
        waitingApproval = null
        if (decision is ApprovalDecision.Allow) {
            try {
                authorizations.remember(request, decision.scope, id, wait.entry)
            } catch (error: Exception) {
                wait.reply.completeExceptionally(error)
                throw error
            }
        }
        wait.reply.complete(decision)
    }

    internal suspend fun requestApproval(
        call: ToolCall,
        message: String,
        entry: HostTools.Entry,
        stillRegistered: () -> Boolean,
    ): ApprovalDecision {
        val wait = mutate {
            check(current.result == null && waitingApproval == null && waitingAnswer == null)
            val timeout = initial.request.approvalTimeoutMillis
            val now = System.currentTimeMillis()
            val expiresAt = if (now > Long.MAX_VALUE - timeout) Long.MAX_VALUE else now + timeout
            val deadline = if (timeout == Long.MAX_VALUE) null else TimeSource.Monotonic.markNow() + timeout.milliseconds
            val request = ApprovalRequest(
                UUID.randomUUID().toString(), call.id, call.name, message, entry.approval.maximum, expiresAt,
            )
            persist(current.copy(pendingApproval = request), TaskEvent.ApprovalRequested(request, current.step))
            WaitingApproval(request, deadline, entry, stillRegistered).also { waitingApproval = it }
        }
        val deadline = wait.deadline ?: return wait.reply.await()
        return withTimeoutOrNull(-deadline.elapsedNow()) { wait.reply.await() } ?: mutate {
            // A reply accepted before expiry may still have been saving when the timer fired.
            if (wait.reply.isCompleted) return@mutate wait.reply.await()
            if (waitingApproval !== wait) throw CancellationException("The Task has finished")
            resolve(wait, ApprovalDecision.Reject)
            ApprovalDecision.Reject
        }
    }

    /** Accept one nonblank reply to the current live question. */
    suspend fun answer(questionId: String, text: String): AnswerResult = mutate {
        val question = current.pendingQuestion
        val wait = waitingAnswer
        if (wait == null || question == null || question.id != questionId || wait.deadline?.hasPassedNow() == true) {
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
        require(prompt.isNotBlank()) { "The question must not be blank" }
        val toolCallId = call?.id ?: UUID.randomUUID().toString()
        val wait = mutate {
            check(current.result == null && waitingAnswer == null)
            val timeout = initial.request.questionTimeoutMillis
            val now = System.currentTimeMillis()
            val expiresAt = if (now > Long.MAX_VALUE - timeout) Long.MAX_VALUE else now + timeout
            val question = UserQuestion(
                UUID.randomUUID().toString(), prompt, toolCallId, expiresAt,
            )
            val deadline = if (timeout == Long.MAX_VALUE) null else TimeSource.Monotonic.markNow() + timeout.milliseconds
            val pending = WaitingAnswer(deadline)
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
            pending.also { waitingAnswer = it }
        }
        val deadline = wait.deadline ?: return wait.reply.await()
        return withTimeoutOrNull(-deadline.elapsedNow()) { wait.reply.await() } ?: mutations.withLock {
            // An answer may have won before the deadline and still been saving when the timer fired.
            if (wait.reply.isCompleted) wait.reply.await() else throw QuestionExpired()
        }
    }

    private fun updates(includeSnapshot: Boolean) = flow {
        val inbox = Channel<TaskEvent>(Channel.UNLIMITED)
        synchronized(observers) {
            if (includeSnapshot) {
                inbox.trySend(TaskEvent.Snapshot(current.step, current.text, current.steps, current.pendingQuestion, current.pendingApproval))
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

    // Bind text deltas to the model loop's active step.
    internal suspend fun publish(update: TaskEvent) = mutate {
        if (current.result != null) throw CancellationException("The Task has finished")
        val event = if (update is TaskEvent.TextDelta) update.copy(stepId = current.step) else update
        val next = when (event) {
            is TaskEvent.Step -> current.copy(steps = current.steps + TaskStep(event.stepId, ""))
            is TaskEvent.TextDelta -> updateStep(event.stepId) { copy(text = text + event.text) }
            is TaskEvent.Tool -> updateStep(event.stepId) {
                if (event.toolCallId in toolCallIds) this else copy(toolCallIds = toolCallIds + event.toolCallId)
            }
            is TaskEvent.Finished -> error("Finish the Task through finish()")
            is TaskEvent.Snapshot -> error("Snapshots are created on subscription")
        }
        persist(next, event)
    }

    internal suspend fun saveInitial(): Boolean = mutate {
        if (current.result != null) return@mutate false
        checkNotNull(records).save(initial)
        true
    }

    internal suspend fun finish(result: TaskResult): Boolean = mutate {
        if (current.result != null) return@mutate false
        persist(current.copy(result = result, pendingQuestion = null, pendingApproval = null), TaskEvent.Finished(result, current.step))
        waitingAnswer = null
        waitingApproval = null
        true
    }

    // Once a transition starts, finish publishing it even if the calling screen goes away.
    private suspend fun <T> mutate(change: suspend () -> T): T =
        mutations.withLock {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { change() }
        }

    private suspend fun persist(next: TaskState, event: TaskEvent, following: TaskEvent? = null) {
        val record = initial.copy(steps = next.steps, result = next.result, pendingQuestion = next.pendingQuestion, pendingApproval = next.pendingApproval)
        checkNotNull(records).save(record)
        if (next.result != null) authorizations.endTask(id)
        deliver(next, event, following)
    }

    private fun updateStep(id: Int, change: TaskStep.() -> TaskStep): TaskState {
        val step = current.steps.last()
        check(step.stepId == id)
        return current.copy(steps = current.steps.dropLast(1) + step.change())
    }

    internal suspend fun recordFailed() = mutate {
        if (current.result != null) return@mutate
        val failure = TaskResult.Failed(TaskResult.Failed.Reason.RecordUnavailable)
        waitingAnswer = null
        waitingApproval = null
        authorizations.endTask(id)
        deliver(current.copy(result = failure, pendingQuestion = null, pendingApproval = null), TaskEvent.Finished(failure, current.step))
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
        return TaskResult.Completed(snapshot.text, emptyList(), emptyList(), snapshot.step, usage)
    }
}
