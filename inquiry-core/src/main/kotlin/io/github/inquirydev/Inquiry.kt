package io.github.inquirydev

import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class Inquiry(modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) {
    private val factories = modelClients.toMap()
    private val records = TaskRecords(recordDirectory)
    private val tasks = ConcurrentHashMap<String, RunningTask>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class RunningTask(val handle: TaskHandle, val execution: Job)

    init {
        require(factories.isNotEmpty()) { "Register at least one Model Client" }
    }

    /** Reattach to a live Task or open its last saved state without starting work. */
    suspend fun get(id: String): TaskHandle? = tasks[id]?.handle ?: record(id)?.let { TaskHandle(it) }

    suspend fun record(id: String): TaskRecord? = records.read(id)

    /** Cancel a live Task once. The terminal result is saved before stopping execution. */
    suspend fun cancel(id: String): Boolean {
        val running = tasks[id] ?: return false
        if (!running.handle.finish(TaskResult.Cancelled)) return false
        running.execution.cancel()
        tasks.remove(id, running)
        return true
    }

    fun submit(request: TaskRequest): TaskHandle {
        val initial = TaskRecord(UUID.randomUUID().toString(), request)
        val task = TaskHandle(initial, records)
        val execution = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (task.saveInitial()) {
                    task.finish(runTask(request, task))
                    tasks.remove(task.id)
                }
            } catch (_: TaskRecords.WriteFailure) {
                // Keep this terminal handle accessible even when its record could not be written.
                task.recordFailed()
            }
        }
        tasks[task.id] = RunningTask(task, execution)
        execution.start()
        return task
    }

    private suspend fun runTask(request: TaskRequest, task: TaskHandle): TaskResult {
        val factory = factories[request.modelClientId]
            ?: return TaskResult.Failed(TaskResult.Failed.Reason.ModelClientMissing)
        return try {
            val client = factory()
            task.publish(TaskEvent.Step(1))
            val emitText: suspend (String) -> Unit = { task.publish(TaskEvent.TextDelta(it)) }
            val usage = if (client is QuestionModelClient) {
                client.generate(request.instruction, { task.askUser(it) }, emitText)
            } else {
                client.generate(request.instruction, emitText)
            }
            task.completed(usage)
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
