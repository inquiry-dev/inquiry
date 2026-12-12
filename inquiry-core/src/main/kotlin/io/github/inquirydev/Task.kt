package io.github.inquirydev

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

data class TaskRequest @JvmOverloads constructor(
    val instruction: String,
    val modelClientId: String,
    val disabledHostTools: Set<String> = emptySet(),
)

data class TokenUsage(val inputTokens: Long, val outputTokens: Long)

sealed interface TaskResult {
    data object LimitReached : TaskResult

    data class Completed(
        val text: String,
        val unconfirmedActions: List<String>,
        val fileIds: List<String>,
        val steps: Int,
        val usage: TokenUsage,
    ) : TaskResult

    data class Failed(val reason: Reason) : TaskResult {
        enum class Reason { ModelClientMissing, ModelClientFailure }
    }
}

sealed interface TaskEvent {
    data class Snapshot(val step: Int, val text: String) : TaskEvent
    data class Step(val number: Int) : TaskEvent
    data class TextDelta(val text: String) : TaskEvent
    data class Finished(val result: TaskResult) : TaskEvent
}

class TaskHandle internal constructor() {
    val id: String = UUID.randomUUID().toString()
    private val result = CompletableDeferred<TaskResult>()
    private val text = StringBuilder()
    private var step = 0
    private var terminal: TaskEvent.Finished? = null
    private val observers = mutableSetOf<Channel<TaskEvent>>()

    /** Live events only. Collection ends when the Task finishes. */
    val events: Flow<TaskEvent> = updates(includeSnapshot = false)

    /** Start with the current step and text, then follow changes without a subscription gap. */
    fun observe(): Flow<TaskEvent> = updates(includeSnapshot = true)

    suspend fun awaitResult(): TaskResult = result.await()

    private fun updates(includeSnapshot: Boolean) = flow {
        val inbox = Channel<TaskEvent>(Channel.UNLIMITED)
        synchronized(observers) {
            if (includeSnapshot) inbox.trySend(TaskEvent.Snapshot(step, text.toString()))
            val end = terminal
            if (end == null) {
                observers.add(inbox)
            } else {
                if (includeSnapshot) inbox.trySend(end)
                inbox.close()
            }
        }
        try {
            emitAll(inbox)
        } finally {
            synchronized(observers) { observers.remove(inbox) }
        }
    }

    internal fun publish(event: TaskEvent) {
        val subscribers = synchronized(observers) {
            check(terminal == null)
            when (event) {
                is TaskEvent.Step -> step = event.number
                is TaskEvent.TextDelta -> text.append(event.text)
                is TaskEvent.Finished -> terminal = event
                is TaskEvent.Snapshot -> error("Snapshots are created on subscription")
            }
            observers.toList()
        }
        // Resume collectors outside the lock. A slow or cancelled screen cannot stall the Task.
        for (subscriber in subscribers) {
            subscriber.trySend(event)
            if (event is TaskEvent.Finished) subscriber.close()
        }
        if (event is TaskEvent.Finished) result.complete(event.result)
    }

    internal fun completed(usage: TokenUsage) =
        TaskResult.Completed(text.toString(), emptyList(), emptyList(), step, usage)
}
