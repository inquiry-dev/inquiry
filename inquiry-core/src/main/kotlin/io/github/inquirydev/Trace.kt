package io.github.inquirydev

import java.security.MessageDigest
import java.util.Base64
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

@Serializable
data class Trace(
    val taskId: String,
    val spans: List<Span>,
    val incomplete: Boolean = false,
    val finishedAtEpochMillis: Long? = null,
) {
    /** Pair this key with stepId. A provider can put arbitrary content in a call ID. */
    fun callKey(toolCallId: String): String = key(taskId, toolCallId)
}

private fun key(taskId: String, call: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest("$taskId:$call".toByteArray())
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

enum class SpanOperation { Task, Step, Model, Tool, Wait, HostOperation }
enum class SpanStatus { Running, Succeeded, Failed, Cancelled, LimitReached, Interrupted }
enum class SpanError {
    PartialResponse, ToolFailure, ToolTimeout, Rejected, Interrupted,
    ModelClientMissing, ModelClientFailure, RecordUnavailable, QuestionExpired, ApprovalExpired, RecoveryUnavailable,
    SensitiveHandoffExpired,
}
enum class WaitReason {
    Retry, Question, Queue, Approval, HostUi, Network, AppSelection, TargetAppGrant, ScreenTakeover,
    FileSelection, SensitiveScreen
}
enum class ToolOperation { Database, Network }

private class ToolScope(val trace: TaskTrace, val parent: Int) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolScope>
}

/** Time a suspending operation inside a registered Host Tool. Outside a handler just run the block. */
suspend fun <T> withToolSpan(operation: ToolOperation, block: suspend () -> T): T {
    val scope = currentCoroutineContext()[ToolScope] ?: return block()
    return scope.trace.child(scope.parent, operation, block)
}

// The public reason is arbitrary Host Tool text. Only the timeout owner knows the category.
internal suspend fun recordToolTimeout() {
    currentCoroutineContext()[ToolScope]?.trace?.timeout()
}

@Serializable
data class Span(
    val id: Int,
    val parentId: Int?,
    val operation: SpanOperation,
    val startedAtEpochMillis: Long,
    val durationMillis: Long? = null,
    val status: SpanStatus = SpanStatus.Running,
    val stepId: Int? = null,
    val modelClientId: String? = null,
    val usage: TokenUsage? = null,
    val attempt: Int? = null,
    val error: SpanError? = null,
    val waitReason: WaitReason? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolOperation: ToolOperation? = null,
)

internal class TaskTrace(private val id: String, private val store: Traces?, recovering: Boolean = false) {
    private val spans = mutableListOf<Span>()
    private val starts = mutableMapOf<Int, TimeSource.Monotonic.ValueTimeMark>()
    private val mutex = Mutex()
    private var step: Int? = null
    private var model: Int? = null
    private var tool: Int? = null
    private var wait: Int? = null
    private var handlerStarted = false
    private var incomplete = false
    private var priorRunMillis = 0L

    private fun open(
        operation: SpanOperation,
        parent: Int?,
        stepId: Int? = step?.let { spans[it].stepId },
        client: String? = null,
        attempt: Int? = null,
        reason: WaitReason? = null,
        call: String? = null,
        name: String? = null,
        child: ToolOperation? = null,
    ): Int {
        val index = spans.size
        starts[index] = TimeSource.Monotonic.markNow()
        spans += Span(
            index, parent, operation, System.currentTimeMillis(), stepId = stepId,
            modelClientId = client, attempt = attempt, waitReason = reason, toolCallId = call,
            toolName = name, toolOperation = child,
        )
        return index
    }

    private fun close(
        index: Int?,
        status: SpanStatus = SpanStatus.Succeeded,
        error: SpanError? = null,
        usage: TokenUsage? = null,
    ) {
        if (index == null) return
        val start = starts.remove(index) ?: return
        val duration = start.elapsedNow().inWholeMilliseconds + if (index == 0) priorRunMillis else 0
        spans[index] = spans[index].copy(
            status = status, durationMillis = duration, usage = usage, error = error,
        )
    }

    // Concurrent children have their own parent in coroutine context. Never hold the lock across a handler.
    private suspend fun <T> update(parked: Boolean = false, change: () -> T): T? = withContext(NonCancellable + Dispatchers.IO) {
        mutex.withLock {
            if (store == null || !store.recording(id)) {
                spans.clear()
                starts.clear()
                return@withLock null
            }
            val value = change()
            store.save(Trace(id, spans.toList(), incomplete), parked)
            if (starts.isEmpty()) spans.clear()
            value
        }
    }

    init {
        if (!recovering && store?.retention?.enabled == true) {
            open(SpanOperation.Task, null)
            store.begin(Trace(id, spans.toList()))
        }
    }

    suspend fun queued() = update {
        wait = open(SpanOperation.Wait, 0, reason = WaitReason.Queue)
    }

    suspend fun start() = update {
        close(wait)
        wait = null
    }

    suspend fun model(stepId: Int, client: String, attempt: Int) = update {
        close(wait)
        wait = null
        close(step)
        step = open(SpanOperation.Step, 0, stepId)
        val previous = spans.lastOrNull { it.operation == SpanOperation.Model && it.stepId == stepId }?.attempt ?: 0
        model = open(SpanOperation.Model, step, client = client.identifier(), attempt = maxOf(attempt, previous + 1))
    }

    suspend fun continueStep(stepId: Int) = update {
        step = open(SpanOperation.Step, 0, stepId)
    }

    suspend fun modelFinished(usage: TokenUsage) = update {
        close(model, usage = usage)
        model = null
    }

    suspend fun modelFailed(usage: TokenUsage) = update {
        close(model, SpanStatus.Failed, SpanError.ModelClientFailure, usage)
        model = null
    }

    suspend fun modelDetail(kind: TraceDetailKind, text: String) {
        val parent = model ?: return
        store?.reviewDetail(id, parent, kind, JsonPrimitive(text))
    }

    suspend fun toolDetail(kind: TraceDetailKind, value: JsonElement) {
        val parent = tool ?: return
        store?.reviewDetail(id, parent, kind, value)
    }

    suspend fun partial(retry: Boolean, usage: TokenUsage?) = update {
        close(model, SpanStatus.Failed, SpanError.PartialResponse, usage)
        close(step, SpanStatus.Failed, SpanError.PartialResponse)
        if (retry) openRetryWait()
    }

    suspend fun resumeRetry() = update { openRetryWait() }

    private fun openRetryWait() {
        wait = open(SpanOperation.Wait, 0, reason = WaitReason.Retry)
    }

    suspend fun waitForNetwork() = update {
        close(wait)
        wait = open(SpanOperation.Wait, 0, reason = WaitReason.Network)
    }

    suspend fun networkInterrupted() = update {
        close(model, SpanStatus.Interrupted)
        close(step, SpanStatus.Interrupted)
    }

    suspend fun park() = update(parked = true) {
        close(wait, SpanStatus.Interrupted)
        starts.keys.toList().asReversed().forEach { close(it, SpanStatus.Interrupted) }
        wait = null
        step = null
        model = null
    }

    suspend fun restore() {
        mutex.withLock {
            store?.resume(id) { trace ->
                spans.clear()
                spans.addAll(trace.spans)
                incomplete = trace.incomplete
                priorRunMillis = spans[0].durationMillis ?: 0
                spans[0] = spans[0].copy(status = SpanStatus.Running, durationMillis = null, error = null)
                starts[0] = TimeSource.Monotonic.markNow()
                trace.copy(spans = spans.toList(), finishedAtEpochMillis = null)
            }
        }
    }

    suspend fun tool(callId: String, registeredName: String?) = update {
        tool = open(SpanOperation.Tool, step, call = key(id, callId), name = registeredName?.identifier())
    }

    suspend fun <T> handler(block: suspend () -> T): T {
        if (store?.recording(id) != true) return block()
        val parent = tool ?: return block()
        update { handlerStarted = true }
        return withContext(ToolScope(this, parent)) { block() }
    }

    suspend fun <T> child(parent: Int, operation: ToolOperation, block: suspend () -> T): T {
        val index = update {
            open(SpanOperation.HostOperation, parent, call = spans[parent].toolCallId, child = operation)
        } ?: return block()
        var status = SpanStatus.Failed
        try {
            val result = withContext(ToolScope(this, index)) { block() }
            status = SpanStatus.Succeeded
            return result
        } finally {
            update { close(index, status) }
        }
    }

    suspend fun timeout() = update {
        close(tool, SpanStatus.Failed, SpanError.ToolTimeout)
    }

    suspend fun toolFinished(result: ToolResult) = update {
        when {
            result.rejected -> close(tool, SpanStatus.Failed, SpanError.Rejected)
            result.error != null -> close(tool, SpanStatus.Failed, SpanError.ToolFailure)
            else -> close(tool)
        }
        tool = null
        handlerStarted = false
    }

    suspend fun question(callId: String) = waitForUser(WaitReason.Question, callId)

    suspend fun waitForUser(reason: WaitReason, callId: String) = update {
        wait = open(SpanOperation.Wait, tool ?: model, reason = reason, call = key(id, callId))
    }

    suspend fun approvalResolved(decision: ApprovalDecision, expired: Boolean) = update {
        val error = when {
            expired -> SpanError.ApprovalExpired
            decision == ApprovalDecision.Reject -> SpanError.Rejected
            else -> null
        }
        if (error == null) close(wait) else close(wait, SpanStatus.Failed, error)
        wait = null
    }

    suspend fun answered() = update {
        close(wait)
        wait = null
    }

    suspend fun finish(result: TaskResult) = update {
        // A stopped handler may already have committed a side effect.
        if (handlerStarted) {
            close(tool, SpanStatus.Interrupted, SpanError.Interrupted)
        }
        starts.keys.toList().asReversed().forEach { close(it, result.spanStatus, result.spanError) }
    }
}

internal val TaskResult.spanStatus: SpanStatus
    get() = when (this) {
        is TaskResult.Completed -> SpanStatus.Succeeded
        is TaskResult.Failed -> SpanStatus.Failed
        TaskResult.Cancelled -> SpanStatus.Cancelled
        TaskResult.LimitReached -> SpanStatus.LimitReached
    }

internal val TaskResult.spanError: SpanError?
    get() = when ((this as? TaskResult.Failed)?.reason) {
        TaskResult.Failed.Reason.ModelClientMissing -> SpanError.ModelClientMissing
        TaskResult.Failed.Reason.ModelClientFailure -> SpanError.ModelClientFailure
        TaskResult.Failed.Reason.RecordUnavailable -> SpanError.RecordUnavailable
        TaskResult.Failed.Reason.QuestionExpired -> SpanError.QuestionExpired
        TaskResult.Failed.Reason.RecoveryUnavailable -> SpanError.RecoveryUnavailable
        TaskResult.Failed.Reason.SensitiveHandoffExpired -> SpanError.SensitiveHandoffExpired
        null -> null
    }

private val identifier = Regex("[A-Za-z0-9_.-]{1,64}")
private fun String.identifier() = takeIf { matches(identifier) }
