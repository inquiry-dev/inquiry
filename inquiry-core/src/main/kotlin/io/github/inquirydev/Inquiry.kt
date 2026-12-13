package io.github.inquirydev

import android.content.ContentResolver
import android.content.Context
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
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
    private val connectivity: Flow<Boolean>,
) {
    constructor(modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) :
        this(modelClients, recordDirectory, null, flowOf(true))

    /** Supply a connectivity signal whose first value is the current availability. */
    constructor(
        modelClients: Map<String, () -> ModelClient>,
        recordDirectory: File? = null,
        connectivity: Flow<Boolean>,
    ) : this(modelClients, recordDirectory, null, connectivity)

    /** Enable Android content documents using the Host App's application resolver. */
    constructor(context: Context, modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) :
        this(
            modelClients, recordDirectory, context.applicationContext.contentResolver,
            androidConnectivity(context.applicationContext),
        )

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

    private fun entry(saved: SavedTask, recovering: Boolean, existing: TaskHandle? = null): TaskQueue.Entry {
        val initial = saved.record
        val task = existing ?: TaskHandle(initial, queue.records, saved.checkpoint ?: TaskCheckpoint(), recovering)
        tasks[task.id] = task
        return TaskQueue.Entry(queue, task, initial, {
            if (saved.hasUnidentifiedCall()) TaskResult.Failed(TaskResult.Failed.Reason.RecoveryUnavailable)
            else runTask(initial.request, task)
        }) { tasks.remove(task.id, task) }
    }

    private suspend fun runTask(
        request: TaskRequest,
        task: TaskHandle,
    ): TaskResult {
        val factory = factories[request.modelClientId]
            ?: return TaskResult.Failed(TaskResult.Failed.Reason.ModelClientMissing)
        val started = TimeSource.Monotonic.markNow()
        val timeout = task.checkpoint.remainingRunMillis ?: request.limits.totalTimeoutMillis
        return try {
            suspend fun run(): TaskResult {
                val client = factory()
                if (client !is NetworkModelClient || !client.requiresNetwork) {
                    return runModelLoop(client, request, tools, task)
                }
                if (connectivity is StateFlow<Boolean>) {
                    return runModelLoop(client, request, tools, task, connectivity)
                }
                return coroutineScope {
                    val online = connectivity.stateIn(this)
                    try {
                        runModelLoop(client, request, tools, task, online)
                    } finally {
                        // The per-Task collection must stop before the queue can advance.
                        coroutineContext.cancelChildren()
                    }
                }
            }
            if (timeout == null) run() else withTimeoutOrNull(timeout) { run() } ?: TaskResult.LimitReached
        } catch (expired: NetworkWaitExpired) {
            currentCoroutineContext().ensureActive()
            val remaining = timeout?.minus(started.elapsedNow().inWholeMilliseconds)
            if (remaining != null && remaining <= 0) return TaskResult.LimitReached
            throw NetworkWaitExpired(expired.checkpoint.copy(remainingRunMillis = remaining))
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
