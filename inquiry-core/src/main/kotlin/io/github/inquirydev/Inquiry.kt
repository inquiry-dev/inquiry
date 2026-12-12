package io.github.inquirydev

import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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

    fun submit(request: TaskRequest): TaskHandle {
        val submitted = request.copy(disabledHostTools = request.disabledHostTools.toSet())
        val initial = TaskRecord(UUID.randomUUID().toString(), submitted)
        val task = TaskHandle(initial, records)
        tasks[task.id] = task
        scope.launch {
            try {
                records.save(initial)
                task.publish(TaskEvent.Finished(runTask(submitted, task)))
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
            suspend fun run() = runModelLoop(factory(), request, tools, task)
            val timeout = request.limits.totalTimeoutMillis
            if (timeout == null) run() else withTimeoutOrNull(timeout) { run() } ?: TaskResult.LimitReached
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
