package io.github.inquirydev

import java.io.File
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class TaskQueue private constructor(val records: TaskRecords) {
    companion object {
        // One FIFO per Host App process. Each entry still belongs to its own record store.
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val lock = Mutex()
        private val waiting = ArrayDeque<Entry>()
        private var running: Running? = null

        // Two Inquiry instances sharing a store must not run or finish the same work
        // independently. Keep neither an unused store nor its factories alive here.
        private val queues = WeakHashMap<File, WeakReference<TaskQueue>>()

        @Synchronized
        fun open(directory: File?): TaskQueue {
            val key = directory?.absoluteFile?.normalize() ?: return TaskQueue(TaskRecords(null))
            queues[key]?.get()?.let { return it }
            queues.remove(key)
            return TaskQueue(TaskRecords(key)).also { queues[key] = WeakReference(it) }
        }
    }

    class Entry(
        val owner: TaskQueue,
        val task: TaskHandle,
        val initial: TaskRecord,
        val run: suspend () -> TaskResult,
        val onSaved: () -> Unit,
    )
    private class Running(val entry: Entry, val execution: Deferred<TaskResult>)

    private val cancelling = mutableSetOf<String>()
    private val parked = mutableMapOf<String, Entry>()
    private var lastOrder: Long? = null

    // A caller's thread, such as Android Main, may be busy or blocked. The shared lock must
    // never wait for it, so every step taken while holding the lock resumes on IO.
    private suspend fun <T> offCaller(action: suspend () -> T): T = withContext(Dispatchers.IO) { action() }

    private fun active(id: String) = running?.entry?.takeIf { it.task.id == id && it.owner === this }
        ?: waiting.firstOrNull { it.task.id == id && it.owner === this }

    private fun visibleRecord(saved: SavedTask): TaskRecord =
        if (active(saved.record.id) == null) saved.parked().record
        else saved.record.copy(networkCheckpoint = null)

    suspend fun record(id: String): TaskRecord? = offCaller {
        lock.withLock { records.readSaved(id)?.let(::visibleRecord) }
    }

    suspend fun unfinished(): List<TaskRecord> = offCaller {
        lock.withLock { records.unfinishedSaved().map(::visibleRecord) }
    }

    suspend fun parked(): List<TaskRecord> = offCaller {
        lock.withLock {
            records.unfinishedSaved()
                .filter { it.record.id !in cancelling && active(it.record.id) == null }
                .map { it.parked().record }
        }
    }

    suspend fun resume(
        id: String,
        hasModel: (String) -> Boolean,
        entry: (SavedTask, Boolean, TaskHandle?) -> Entry,
    ): TaskHandle? = offCaller {
        lock.withLock {
            if (id in cancelling) return@withLock null
            active(id)?.let { return@withLock it.task.takeIf { task -> task.state.value.result == null } }
            val saved = records.readSaved(id) ?: return@withLock null
            if (saved.record.result != null) return@withLock null
            val failure = when {
                !saved.canResume() -> TaskResult.Failed.Reason.RecoveryUnavailable
                !hasModel(saved.record.request.modelClientId) -> TaskResult.Failed.Reason.ModelClientMissing
                else -> null
            }
            if (failure != null) {
                return@withLock withContext(NonCancellable) {
                    val result = TaskResult.Failed(failure)
                    val previous = parked[id]
                    if (previous != null) {
                        previous.task.finish(result)
                        parked.remove(id)
                        previous.onSaved()
                        return@withContext previous.task
                    }
                    // Retain historical waits and call facts for inspection.
                    val terminal = saved.parked().record.copy(result = result, queueOrder = null)
                    records.save(terminal)
                    records.authorizations.endTask(id)
                    records.traces.finishSaved(id, result)
                    TaskHandle(terminal)
                }
            }
            val recovered = saved.forResume()
            val order = if (running != null) {
                (records.unfinished().mapNotNull { it.queueOrder }.minOrNull() ?: 0L) - 1
            } else null
            withContext(NonCancellable) {
                val admitted = recovered.copy(record = recovered.record.copy(
                    queueOrder = order,
                    networkCheckpoint = recovered.record.networkCheckpoint.takeIf { order != null },
                ))
                records.save(admitted.record, admitted.checkpoint)
                val previous = parked.remove(id)
                previous?.onSaved?.invoke()
                val next = entry(admitted, true, previous?.task)
                next.task.trace.restore()
                if (previous != null) next.task.resumed(queued = order != null)
                if (order == null) {
                    launchExecution(next)
                } else {
                    next.task.trace.queued()
                    waiting.addFirst(next)
                }
                next.task
            }
        }
    }

    suspend fun delete(id: String): Boolean = offCaller { lock.withLock { records.delete(id) } }

    // Share the admission lock with append so a follow-up cannot slip into a closing Conversation.
    suspend fun closeConversation(id: String): ConversationCloseResult = offCaller {
        lock.withLock {
            records.withConversationLock {
                if (!records.hasConversation(id)) return@withConversationLock ConversationCloseResult.Unavailable
                val active = running?.entry?.let {
                    it.owner === this && it.task.conversationId == id && it.task.state.value.result == null
                } == true
                val queued = waiting.any { it.owner === this && it.task.conversationId == id }
                if (active || queued || records.unfinished().any { it.conversationId == id }) {
                    return@withConversationLock ConversationCloseResult.Unfinished
                }
                records.files.close(id)
                ConversationCloseResult.Closed
            }
        }
    }

    suspend fun deleteHistory(id: String): Boolean = offCaller {
        lock.withLock {
            records.withConversationLock {
                if (!records.hasConversation(id) || !records.files.isClosed(id)) return@withConversationLock false
                records.deleteHistory(id)
                true
            }
        }
    }

    suspend fun cancel(id: String): Boolean = offCaller { cancelOffCaller(id) }

    private suspend fun cancelOffCaller(id: String): Boolean {
        val execution: Deferred<TaskResult>?
        val queued: Entry?
        lock.withLock {
            if (id in cancelling) return false
            execution = running?.takeIf { it.entry.task.id == id && it.entry.owner === this }?.execution
            if (execution?.isCancelled == true) return false
            queued = waiting.firstOrNull { it.owner === this && it.task.id == id }
            if (queued != null) waiting.remove(queued)
            if (execution == null && queued == null) {
                val paused = parked[id] ?: return cancelSaved(id)
                return try {
                    paused.task.finish(TaskResult.Cancelled)
                    parked.remove(id)
                    paused.onSaved()
                    true
                } catch (_: TaskRecords.WriteFailure) {
                    false
                }
            }
            cancelling.add(id)
        }
        // Cancellation handlers and terminal observers may call back into Inquiry.
        return withContext(NonCancellable) {
            try {
                if (execution != null) {
                    execution.cancel()
                    execution.isCancelled
                } else {
                    finish(checkNotNull(queued), TaskResult.Cancelled)
                    true
                }
            } finally {
                lock.withLock { cancelling.remove(id) }
            }
        }
    }

    private suspend fun cancelSaved(id: String): Boolean {
        // Saved work from an earlier process is never added to the live queue.
        val saved = records.readSaved(id)?.parked()?.record ?: return false
        if (saved.result != null) return false
        return try {
            records.save(
                saved.copy(
                    steps = saved.steps.clearHostUi(), result = TaskResult.Cancelled, pendingQuestion = null,
                    queueOrder = null, pendingApproval = null, pendingNetworkWait = null, networkCheckpoint = null,
                ),
            )
            records.traces.finishSaved(id, TaskResult.Cancelled)
            true
        } catch (_: TaskRecords.WriteFailure) {
            false
        }
    }

    private suspend fun finish(entry: Entry, result: TaskResult) {
        try {
            entry.task.finish(result)
            entry.onSaved()
        } catch (_: TaskRecords.WriteFailure) {
            entry.task.recordFailed()
        }
    }

    suspend fun append(id: String, request: TaskRequest, entry: (TaskRecord) -> Entry): FollowUpResult =
        offCaller {
            lock.withLock {
                // Commit the successor and its FIFO position in the same record. The queue lock
                // keeps cancellation and other submissions out until the live entry is installed.
                val order = if (running == null) null else nextOrder()
                records.append(id, request, order) { child ->
                    val next = entry(child)
                    if (order == null) {
                        launchExecution(next)
                    } else {
                        next.task.trace.queued()
                        waiting.addLast(next)
                    }
                    next.task
                }
            }
        }

    fun enqueue(entry: Entry): TaskHandle {
        // Enter the FIFO before submit returns. Disk access and model code run off the caller.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            lock.withLock {
                if (running == null) start(entry) else waitForTurn(entry)
            }
        }
        return entry.task
    }

    private suspend fun nextOrder(): Long {
        val previous = lastOrder ?: records.unfinished().lastOrNull()?.queueOrder ?: 0L
        return (previous + 1).also { lastOrder = it }
    }

    private suspend fun waitForTurn(entry: Entry) {
        try {
            records.save(entry.initial.copy(queueOrder = nextOrder()), entry.task.checkpoint)
            entry.task.trace.queued()
            waiting.addLast(entry)
        } catch (_: TaskRecords.WriteFailure) {
            scope.launch { entry.task.recordFailed() }
        }
    }

    private suspend fun start(entry: Entry) {
        try {
            records.save(entry.initial.copy(queueOrder = null, networkCheckpoint = null), entry.task.checkpoint)
            entry.task.trace.start()
        } catch (_: TaskRecords.WriteFailure) {
            scope.launch { entry.task.recordFailed() }
            return
        }
        launchExecution(entry)
    }

    private fun launchExecution(entry: Entry) {
        // The Deferred arbitrates completion vs cancellation. Only its waiter can publish
        // the terminal result, after all model and tool code has unwound.
        val execution = scope.async(start = CoroutineStart.LAZY) { entry.run() }
        running = Running(entry, execution)
        scope.launch {
            entry.task.started(execution)
            awaitAndAdvance(entry, execution)
        }
    }

    private suspend fun awaitAndAdvance(entry: Entry, execution: Deferred<TaskResult>) {
        var checkpoint: NetworkCheckpoint? = null
        try {
            val result = try {
                execution.await()
            } catch (_: CancellationException) {
                TaskResult.Cancelled
            }
            finish(entry, result)
        } catch (expired: NetworkWaitExpired) {
            checkpoint = expired.checkpoint
        } catch (_: TaskRecords.WriteFailure) {
            entry.task.recordFailed()
        } finally {
            lock.withLock {
                running = null
                if (checkpoint != null) {
                    try {
                        entry.task.park(checkpoint)
                        entry.owner.parked[entry.task.id] = entry
                    } catch (_: TaskRecords.WriteFailure) {
                        entry.task.recordFailed()
                        entry.onSaved()
                    }
                }
                // A failed promotion must not strand later Tasks.
                while (running == null && waiting.isNotEmpty()) {
                    val next = waiting.removeFirst()
                    next.owner.start(next)
                }
            }
        }
    }
}
