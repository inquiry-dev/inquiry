package io.github.inquirydev

import android.content.ContentResolver
import android.content.Context
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

sealed interface FollowUpResult {
    data class Started(val task: TaskHandle) : FollowUpResult
    data class NotLatest(val latestTaskId: String) : FollowUpResult
    data object Unfinished : FollowUpResult
    data object Unavailable : FollowUpResult
}

class Inquiry private constructor(
    modelClients: Map<String, () -> ModelClient>,
    recordDirectory: File?,
    resolver: ContentResolver?,
) {
    constructor(modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) :
        this(modelClients, recordDirectory, null)

    /** Enable Android content documents using the Host App's application resolver. */
    constructor(context: Context, modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) :
        this(modelClients, recordDirectory, context.applicationContext.contentResolver)

    val authorizations get() = queue.records.authorizations
    private val factories = modelClients.toMap()
    private val queue = TaskQueue.open(recordDirectory)
    val traces: Traces = queue.records.traces
    val conversations = Conversations(queue, resolver)
    val tools = HostTools(conversations)
    private val tasks = ConcurrentHashMap<String, TaskHandle>()

    init {
        require(factories.isNotEmpty()) { "Register at least one Model Client" }
    }

    /** Reattach to a live Task or open its last saved state without starting work. */
    suspend fun get(id: String): TaskHandle? {
        val live = tasks[id]
        if (live != null) {
            val result = live.state.value.result
            if (result == null || result == TaskResult.Failed(TaskResult.Failed.Reason.RecordUnavailable)) return live
        }
        return record(id)?.let { live ?: TaskHandle(it) }
    }

    suspend fun record(id: String): TaskRecord? = queue.record(id)

    /** Delete a finished Task and its Trace. Deleting the root also releases its Conversation's File IDs. */
    suspend fun delete(id: String): Boolean {
        if (!queue.delete(id)) return false
        tasks.remove(id)
        return true
    }

    /** Saved Tasks still awaiting their turn, in submission order. */
    suspend fun queue(): List<TaskRecord> = unfinished().filter { it.isQueued }

    /** Includes interrupted records. Reading this list never schedules work. */
    suspend fun unfinished(): List<TaskRecord> = queue.unfinished()

    /** Saved unfinished Tasks with no execution in this process. Use these records for a return notice. */
    suspend fun awaitingResume(): List<TaskRecord> = queue.parked()

    /** Resume saved work after user confirmation. Repeated calls return the same live handle. */
    suspend fun resume(id: String): TaskHandle? = queue.resume(id, ::entry)

    /** True if this call won cancellation. Use awaitResult() to wait for live work to stop. */
    suspend fun cancel(id: String): Boolean = queue.cancel(id)

    /** Append only to the specified finished head. Never retarget a stale screen's instruction. */
    suspend fun followUp(previousTaskId: String, request: TaskRequest): FollowUpResult {
        val live = tasks[previousTaskId]
        if (live != null && live.state.value.result == null) return FollowUpResult.Unfinished
        val submitted = request.snapshot()
        return try {
            queue.append(previousTaskId, submitted, ::entry)
        } catch (_: IOException) {
            FollowUpResult.Unavailable
        }
    }

    fun submit(request: TaskRequest): TaskHandle =
        queue.enqueue(entry(TaskRecord(UUID.randomUUID().toString(), request.snapshot())))

    private fun TaskRequest.snapshot() = copy(disabledHostTools = disabledHostTools.toSet())

    private fun entry(initial: TaskRecord) = entry(SavedTask(initial, TaskCheckpoint()), false)

    private fun entry(saved: SavedTask, recovering: Boolean): TaskQueue.Entry {
        val initial = saved.record
        val task = TaskHandle(initial, queue.records, saved.checkpoint ?: TaskCheckpoint(), recovering)
        tasks[task.id] = task
        return TaskQueue.Entry(queue, task, {
            if (saved.hasUnidentifiedCall()) TaskResult.Failed(TaskResult.Failed.Reason.RecoveryUnavailable)
            else runTask(initial.request, task)
        }) { tasks.remove(task.id, task) }
    }

    private suspend fun runTask(request: TaskRequest, task: TaskHandle): TaskResult {
        val factory = factories[request.modelClientId]
            ?: return TaskResult.Failed(TaskResult.Failed.Reason.ModelClientMissing)
        return try {
            suspend fun run() = runModelLoop(factory(), request, tools, task)
            val timeout = request.limits.totalTimeoutMillis
            if (timeout == null) run() else withTimeoutOrNull(timeout) { run() } ?: TaskResult.LimitReached
        } catch (error: TaskRecords.WriteFailure) {
            throw error
        } catch (_: QuestionExpired) {
            TaskResult.Failed(TaskResult.Failed.Reason.QuestionExpired)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure)
        }
    }
}

fun interface ModelClient {
    /** Emit deltas in order before returning the usage for this call. */
    suspend fun generate(instruction: String, emitText: suspend (String) -> Unit): TokenUsage
}
