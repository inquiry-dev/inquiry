package io.github.inquirydev

import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class Inquiry(modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) {
    private val factories = modelClients.toMap()
    private val queue = TaskQueue.open(recordDirectory)
    private val tasks = ConcurrentHashMap<String, TaskHandle>()

    init {
        require(factories.isNotEmpty()) { "Register at least one Model Client" }
    }

    /** Reattach to a live Task or open its last saved state without starting work. */
    suspend fun get(id: String): TaskHandle? = tasks[id] ?: record(id)?.let { TaskHandle(it) }

    suspend fun record(id: String): TaskRecord? = queue.record(id)

    /** Saved Tasks still awaiting their turn, in submission order. */
    suspend fun queue(): List<TaskRecord> = unfinished().filter { it.isQueued }

    /** Includes interrupted records. Reading this list never schedules work. */
    suspend fun unfinished(): List<TaskRecord> = queue.unfinished()

    /** True if this call won cancellation. Use awaitResult() to wait for live work to stop. */
    suspend fun cancel(id: String): Boolean = queue.cancel(id)

    fun submit(request: TaskRequest): TaskHandle {
        val initial = TaskRecord(UUID.randomUUID().toString(), request)
        val task = TaskHandle(initial, queue.records)
        tasks[task.id] = task
        queue.enqueue(task, { runTask(request, task) }) { tasks.remove(task.id) }
        return task
    }

    private suspend fun runTask(request: TaskRequest, task: TaskHandle): TaskResult {
        val factory = factories[request.modelClientId]
            ?: return TaskResult.Failed(TaskResult.Failed.Reason.ModelClientMissing)
        return try {
            val client = factory()
            task.publish(TaskEvent.Step(1))
            val usage = client.generate(request.instruction) { task.publish(TaskEvent.TextDelta(it)) }
            task.completed(usage)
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
