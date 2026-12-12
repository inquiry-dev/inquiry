package io.github.inquirydev

import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

sealed interface FollowUpResult {
    data class Started(val task: TaskHandle) : FollowUpResult
    data class NotLatest(val latestTaskId: String) : FollowUpResult
    data object Unfinished : FollowUpResult
    data object Unavailable : FollowUpResult
}

class Inquiry(modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) {
    val tools = HostTools()
    private val factories = modelClients.toMap()
    private val records = TaskRecords(recordDirectory)
    private val tasks = ConcurrentHashMap<String, TaskHandle>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        require(factories.isNotEmpty()) { "Register at least one Model Client" }
    }

    /** Reattach to a live Task or open its last saved state without starting work. */
    suspend fun get(id: String): TaskHandle? = tasks[id] ?: record(id)?.let { TaskHandle(it) }

    suspend fun record(id: String): TaskRecord? = records.read(id)

    /** Append only to the specified finished head. Never retarget a stale screen's instruction. */
    suspend fun followUp(previousTaskId: String, request: TaskRequest): FollowUpResult {
        val live = tasks[previousTaskId]
        if (live != null && live.state.value.result == null) return FollowUpResult.Unfinished
        val submitted = request.snapshot()
        return try {
            records.append(previousTaskId, submitted) { start(it) }
        } catch (_: IOException) {
            FollowUpResult.Unavailable
        }
    }

    fun submit(request: TaskRequest): TaskHandle =
        start(TaskRecord(UUID.randomUUID().toString(), request.snapshot()))

    private fun TaskRequest.snapshot() = copy(disabledHostTools = disabledHostTools.toSet())

    private fun start(initial: TaskRecord): TaskHandle {
        val task = TaskHandle(initial, records)
        tasks[task.id] = task
        scope.launch {
            try {
                if (initial.previousTaskId == null) records.save(initial)
                task.publish(TaskEvent.Finished(runTask(initial.request, task)))
                tasks.remove(task.id)
            } catch (_: TaskRecords.WriteFailure) {
                // Keep this terminal handle accessible even when its record could not be written.
                task.recordFailed()
            }
        }
        return task
    }

    private suspend fun runTask(request: TaskRequest, task: TaskHandle): TaskResult {
        val factory = factories[request.modelClientId]
            ?: return TaskResult.Failed(TaskResult.Failed.Reason.ModelClientMissing)
        return try {
            val client = factory()
            runModelLoop(client, request, tools, task)
        } catch (error: TaskRecords.WriteFailure) {
            throw error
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
