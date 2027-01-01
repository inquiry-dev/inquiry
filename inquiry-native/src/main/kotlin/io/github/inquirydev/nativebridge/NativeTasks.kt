package io.github.inquirydev.nativebridge

import io.github.inquirydev.AnswerResult
import io.github.inquirydev.ApprovalDecision
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.TaskRequest
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Bind this adapter in native code to control the Kotlin host's [Inquiry] instance. */
class NativeTasks(internal val inquiry: Inquiry) {
    init {
        System.loadLibrary("inquiry")
    }
}

private object NativeTaskBridge {
    // Order matches task_command in inquiry_task.c.
    private enum class Command { Submit, FollowUp, Observe, Record, Result, Cancel, Answer, RespondToApproval }

    private class Observation(val sessionId: Long, val job: Job)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private var nextId = 0L
    private val sessions = mutableMapOf<Long, Inquiry>()
    private val observations = mutableMapOf<Long, Observation>()

    @JvmStatic
    fun open(adapter: Any?): Long {
        val inquiry = (adapter as? NativeTasks)?.inquiry ?: return 0
        return synchronized(lock) {
            if (nextId == Long.MAX_VALUE) return 0
            (++nextId).also { sessions[it] = inquiry }
        }
    }

    @JvmStatic
    fun close(sessionId: Long) {
        val stopped = synchronized(lock) {
            if (sessions.remove(sessionId) == null) return
            val owned = observations.filterValues { it.sessionId == sessionId }
            observations.keys.removeAll(owned.keys)
            owned.values
        }
        stopped.forEach { it.job.cancel() }
    }

    @JvmStatic
    fun unsubscribe(operation: Long): Boolean {
        val observation = synchronized(lock) { observations.remove(operation) } ?: return false
        observation.job.cancel()
        return true
    }

    @JvmStatic
    fun launch(
        sessionId: Long,
        commandId: Int,
        taskId: ByteArray?,
        requestId: ByteArray?,
        payload: ByteArray?,
        callback: Long,
        data: Long,
        release: Long,
    ): Long {
        val command = Command.entries.getOrNull(commandId) ?: return 0
        val (operation, job) = synchronized(lock) {
            val inquiry = sessions[sessionId] ?: return 0
            if (nextId == Long.MAX_VALUE) return 0
            val id = ++nextId
            val job = scope.launch(start = CoroutineStart.LAZY) {
                var task: String? = null
                val reply = try {
                    task = taskId?.decodeToString(throwOnInvalidSequence = true)
                    if (command == Command.Observe) {
                        observe(inquiry, checkNotNull(task)) { event -> send(callback, data, id, event) }
                        return@launch
                    }
                    execute(
                        inquiry, command, task, requestId?.decodeToString(throwOnInvalidSequence = true),
                        payload?.decodeToString(throwOnInvalidSequence = true),
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (_: IllegalArgumentException) {
                    taskMessage("invalidRequest", task)
                } catch (_: CharacterCodingException) {
                    taskMessage("invalidRequest", task)
                } catch (_: Exception) {
                    taskMessage("unavailable", task)
                }
                send(callback, data, id, reply)
            }
            if (command == Command.Observe) observations[id] = Observation(sessionId, job)
            id to job
        }
        job.invokeOnCompletion {
            if (command == Command.Observe) synchronized(lock) { observations.remove(operation) }
            if (release != 0L) release(release, data)
        }
        job.start()
        return operation
    }

    private suspend fun send(callback: Long, data: Long, operation: Long, message: JsonObject) {
        val json = message.toString().encodeToByteArray()
        currentCoroutineContext().ensureActive()
        if (!deliver(callback, data, operation, json)) {
            throw CancellationException("Unable to deliver native Task callback")
        }
    }

    private suspend fun observe(inquiry: Inquiry, id: String, emit: suspend (JsonObject) -> Unit) {
        val task = inquiry.get(id)
        if (task == null) {
            emit(taskMessage("notFound", id))
            return
        }
        task.observe().collect { emit(it.toNativeMessage(id)) }
        if (task.state.value.isInterrupted) emit(taskMessage("interrupted", id))
    }

    private suspend fun execute(
        inquiry: Inquiry,
        command: Command,
        taskId: String?,
        requestId: String?,
        payload: String?,
    ): JsonObject {
        if (command == Command.Submit) {
            val task = inquiry.submit(taskJson.decodeFromString<TaskRequest>(requireNotNull(payload)))
            return taskMessage("started", task.id) { put("conversationId", task.conversationId) }
        }
        val id = requireNotNull(taskId)
        return when (command) {
            Command.FollowUp -> when (
                val result = inquiry.followUp(id, taskJson.decodeFromString<TaskRequest>(requireNotNull(payload)))
            ) {
                is FollowUpResult.Started -> taskMessage("started", result.task.id) {
                    put("conversationId", result.task.conversationId)
                    put("previousTaskId", id)
                }
                is FollowUpResult.NotLatest -> taskMessage("notLatest", id) { put("latestTaskId", result.latestTaskId) }
                FollowUpResult.Unfinished -> taskMessage("unfinished", id)
                FollowUpResult.Unavailable -> taskMessage("unavailable", id)
            }
            Command.Record -> {
                val record = inquiry.record(id) ?: return taskMessage("notFound", id)
                taskMessage("record", id) { value("record", record) }
            }
            Command.Result -> {
                val task = inquiry.get(id) ?: return taskMessage("notFound", id)
                if (task.state.value.isInterrupted) return taskMessage("interrupted", id)
                val result = task.awaitResult()
                taskMessage("result", id) { value("result", result) }
            }
            Command.Cancel -> taskMessage(if (inquiry.cancel(id)) "cancelled" else "notCancelled", id)
            Command.Answer, Command.RespondToApproval -> {
                val task = inquiry.get(id) ?: return taskMessage("notFound", id)
                val request = requireNotNull(requestId)
                val input = requireNotNull(payload)
                val answer = when (command) {
                    Command.Answer -> task.answer(request, input)
                    else -> task.respond(request, approvalDecision(input))
                }
                taskMessage(if (answer == AnswerResult.Applied) "applied" else "noLongerPending", id) {
                    put("requestId", request)
                }
            }
            Command.Submit, Command.Observe -> error("Handled separately")
        }
    }

    private fun approvalDecision(payload: String): ApprovalDecision {
        val input = taskJson.parseToJsonElement(payload).jsonObject
        val kind = input["kind"] as? JsonPrimitive
        require(kind != null && kind.isString)
        return when (kind.content) {
            "reject" -> {
                require(input.size == 1)
                ApprovalDecision.Reject
            }
            "allow" -> {
                val name = input["scope"] as? JsonPrimitive
                require(input.size == 2 && name != null && name.isString)
                ApprovalDecision.Allow(ApprovalScope.valueOf(name.content))
            }
            else -> throw IllegalArgumentException()
        }
    }

    @JvmStatic private external fun deliver(callback: Long, data: Long, operation: Long, json: ByteArray): Boolean
    @JvmStatic private external fun release(callback: Long, data: Long)
}
