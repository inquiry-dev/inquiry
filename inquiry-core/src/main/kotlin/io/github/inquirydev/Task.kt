package io.github.inquirydev

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class TaskRequest @JvmOverloads constructor(
    val instruction: String,
    val modelClientId: String,
    val disabledHostTools: Set<String> = emptySet(),
)

@Serializable
data class TokenUsage(val inputTokens: Long, val outputTokens: Long)

@Serializable
sealed interface TaskResult {
    @Serializable
    @SerialName("limitReached")
    data object LimitReached : TaskResult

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
        enum class Reason { ModelClientMissing, ModelClientFailure, RecordUnavailable }
    }
}

sealed interface TaskEvent {
    /** One-based within the Task, or zero before the first model call. */
    val stepId: Int

    data class Snapshot(
        val step: Int,
        val text: String,
        val steps: List<TaskStep> = if (step == 0) emptyList() else listOf(TaskStep(step, text)),
    ) : TaskEvent {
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
) {
    val step: Int get() = steps.lastOrNull()?.stepId ?: 0
    val text: String get() = steps.joinToString("") { it.text }
}

/** Step IDs are one-based within a Task. */
@Serializable
data class TaskStep(
    val stepId: Int,
    val text: String,
    val toolCallIds: List<String> = emptyList(),
    val exchanges: List<ToolExchange> = emptyList(),
    val summarized: Boolean = false,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(stepId: Int, text: String, toolCallIds: List<String> = emptyList()) :
        this(stepId, text, toolCallIds, emptyList())

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(stepId: Int = this.stepId, text: String = this.text, toolCallIds: List<String> = this.toolCallIds) =
        TaskStep(stepId, text, toolCallIds, exchanges, summarized)
}

@Serializable
data class TaskRecord(
    val id: String,
    val request: TaskRequest,
    val steps: List<TaskStep> = emptyList(),
    val result: TaskResult? = null,
    val conversationId: String = id,
    val previousTaskId: String? = null,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(id: String, request: TaskRequest, steps: List<TaskStep> = emptyList(), result: TaskResult? = null) :
        this(id, request, steps, result, id)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        id: String = this.id,
        request: TaskRequest = this.request,
        steps: List<TaskStep> = this.steps,
        result: TaskResult? = this.result,
    ) = TaskRecord(id, request, steps, result, conversationId, previousTaskId)
}

class TaskHandle internal constructor(
    private val initial: TaskRecord,
    private val records: TaskRecords? = null,
) {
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
            turns += ConversationTurn(record.id, record.request.instruction, record.steps)
            previous = record.previousTaskId
        }
        return turns.asReversed()
    }

    private val result = CompletableDeferred<TaskResult>().apply { initial.result?.let { complete(it) } }
    private var current = TaskState(initial.steps, initial.result, records == null && initial.result == null)
    private val latest = MutableStateFlow(current)
    private val observers = mutableSetOf<Channel<TaskEvent>>()
    private val calls = mutableMapOf<String, ToolCall>()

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

    private fun updates(includeSnapshot: Boolean) = flow {
        val inbox = Channel<TaskEvent>(Channel.UNLIMITED)
        synchronized(observers) {
            if (includeSnapshot) inbox.trySend(TaskEvent.Snapshot(current.step, current.text, current.steps))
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

    // The model loop is the single writer. Bind deltas and terminal events to its active step.
    internal suspend fun publish(update: TaskEvent) {
        check(current.result == null)
        val event = when (update) {
            is TaskEvent.TextDelta -> update.copy(stepId = current.step)
            is TaskEvent.Finished -> update.copy(stepId = current.step)
            else -> update
        }
        val next = when (event) {
            is TaskEvent.Step -> current.copy(steps = current.steps + TaskStep(event.stepId, ""))
            is TaskEvent.TextDelta -> updateStep(event.stepId) { copy(text = text + event.text) }
            is TaskEvent.Tool -> updateStep(event.stepId) {
                when (event) {
                    is TaskEvent.Tool.Call -> {
                        calls[event.toolCallId] = event.call
                        copy(toolCallIds = toolCallIds + event.toolCallId)
                    }
                    is TaskEvent.Tool.Result -> {
                        val call = checkNotNull(calls.remove(event.toolCallId))
                        copy(exchanges = exchanges + ToolExchange(call, event.result))
                    }
                    else -> this
                }
            }
            is TaskEvent.Finished -> current.copy(result = event.result)
            is TaskEvent.Snapshot -> error("Snapshots are created on subscription")
        }
        checkNotNull(records).save(initial.copy(steps = next.steps, result = next.result))
        deliver(next, event)
    }

    private fun updateStep(id: Int, change: TaskStep.() -> TaskStep): TaskState {
        val step = current.steps.last()
        check(step.stepId == id)
        return current.copy(steps = current.steps.dropLast(1) + step.change())
    }

    internal fun recordFailed() {
        val failure = TaskResult.Failed(TaskResult.Failed.Reason.RecordUnavailable)
        deliver(current.copy(result = failure), TaskEvent.Finished(failure, current.step))
    }

    private fun deliver(next: TaskState, event: TaskEvent) {
        val subscribers = synchronized(observers) {
            current = next
            observers.toList()
        }
        // Resume collectors outside the lock. A slow or cancelled screen cannot stall the Task.
        latest.value = next
        for (subscriber in subscribers) {
            subscriber.trySend(event)
            if (event is TaskEvent.Finished) subscriber.close()
        }
        if (event is TaskEvent.Finished) result.complete(event.result)
    }

    internal fun completed(usage: TokenUsage) =
        TaskResult.Completed(current.text, emptyList(), emptyList(), current.step, usage)
}
