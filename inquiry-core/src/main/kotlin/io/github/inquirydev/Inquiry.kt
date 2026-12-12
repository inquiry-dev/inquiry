package io.github.inquirydev

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class Inquiry(modelClients: Map<String, () -> ModelClient>) {
    private val factories = modelClients.toMap()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        require(factories.isNotEmpty()) { "Register at least one Model Client" }
    }

    fun submit(request: TaskRequest): TaskHandle {
        val task = TaskHandle()
        scope.launch {
            task.publish(TaskEvent.Finished(runTask(request, task)))
        }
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
