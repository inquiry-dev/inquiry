package io.github.inquirydev

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.Collections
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
    context: Context?,
    modelClients: Map<String, () -> ModelClient>,
    recordDirectory: File?,
    fixedUrls: Set<String>,
) {
    constructor(modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) :
        this(null, modelClients, recordDirectory, emptySet())

    /** Enable Android content documents and URL tools for the Host App. */
    constructor(context: Context, modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) :
        this(context.applicationContext, modelClients, recordDirectory, emptySet())

    /** Enable opening these exact, developer-configured pages in addition to direct User URLs. */
    constructor(
        context: Context,
        modelClients: Map<String, () -> ModelClient>,
        fixedUrls: Set<String>,
        recordDirectory: File? = null,
    ) : this(context.applicationContext, modelClients, recordDirectory, fixedUrls.toSet())

    private val factories = modelClients.toMap()
    private val queue = TaskQueue.open(recordDirectory)
    val authorizations = queue.records.authorizations.forTargetApps(context?.noBackupFilesDir)
    val traces: Traces = queue.records.traces
    val conversations = Conversations(queue, context?.contentResolver)
    val tools = HostTools(conversations, context?.let { UrlTools(it, fixedUrls, authorizations) })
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

    private fun TaskRequest.snapshot() = copy(
        disabledHostTools = disabledHostTools.toSet(),
        allowedApps = allowedApps?.let { Collections.unmodifiableSet(it.toSet()) },
        targetApps = Collections.unmodifiableMap(targetApps.toMap()),
        directUrls = Collections.unmodifiableSet(directUrls.toSet()),
    )

    private fun entry(initial: TaskRecord): TaskQueue.Entry {
        val task = TaskHandle(initial, queue.records)
        tasks[task.id] = task
        return TaskQueue.Entry(queue, task, { runTask(initial.request, task) }) { tasks.remove(task.id) }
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
