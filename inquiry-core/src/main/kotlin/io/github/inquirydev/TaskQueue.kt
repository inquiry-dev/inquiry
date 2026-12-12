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

    private class Entry(val task: TaskHandle, val run: suspend () -> TaskResult, val onSaved: () -> Unit)
    private class Running(val id: String, val execution: Deferred<TaskResult>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private val waiting = linkedMapOf<String, Entry>()
    private var running: Running? = null
    private var lastOrder: Long? = null

    suspend fun record(id: String) = lock.withLock { records.read(id) }
    suspend fun unfinished() = lock.withLock { records.unfinished() }

    suspend fun cancel(id: String): Boolean = lock.withLock {
        val active = running
        if (active?.id == id) {
            if (active.execution.isCancelled) return false
            active.execution.cancel()
            return active.execution.isCancelled
        }
        val queued = waiting.remove(id)
        if (queued != null) {
            withContext(NonCancellable) { finish(queued, TaskResult.Cancelled) }
            return true
        }
        // Saved work from an earlier process is never added to the live queue.
        val saved = records.read(id) ?: return false
        if (saved.result != null) return false
        try {
            records.save(saved.copy(result = TaskResult.Cancelled, queueOrder = null))
            true
        } catch (_: TaskRecords.WriteFailure) {
            false
        }
    }

    private suspend fun finish(entry: Entry, result: TaskResult) {
        try {
            entry.task.publish(TaskEvent.Finished(result))
            entry.onSaved()
        } catch (_: TaskRecords.WriteFailure) {
            entry.task.recordFailed()
        }
    }

    fun enqueue(task: TaskHandle, run: suspend () -> TaskResult, onSaved: () -> Unit) {
        // Enter the FIFO before submit returns. Disk access and model code run off the caller.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            lock.withLock {
                val entry = Entry(task, run, onSaved)
                if (running == null) start(entry) else waitForTurn(entry)
            }
        }
    }

    private suspend fun waitForTurn(entry: Entry) {
        val previous = lastOrder ?: records.unfinished().lastOrNull()?.queueOrder ?: 0L
        lastOrder = previous + 1
        try {
            records.save(entry.task.initial.copy(queueOrder = lastOrder))
            waiting[entry.task.id] = entry
        } catch (_: TaskRecords.WriteFailure) {
            entry.task.recordFailed()
        }
    }

    private suspend fun start(entry: Entry) {
        try {
            records.save(entry.task.initial)
        } catch (_: TaskRecords.WriteFailure) {
            entry.task.recordFailed()
            return
        }
        entry.task.started()
        // The Deferred arbitrates completion vs cancellation. Only its waiter can publish
        // the terminal result, after all model and tool code has unwound.
        val execution = scope.async { entry.run() }
        running = Running(entry.task.id, execution)
        scope.launch { awaitAndAdvance(entry, execution) }
    }

    private suspend fun awaitAndAdvance(entry: Entry, execution: Deferred<TaskResult>) {
        try {
            val result = try {
                execution.await()
            } catch (_: CancellationException) {
                TaskResult.Cancelled
            }
            finish(entry, result)
        } catch (_: TaskRecords.WriteFailure) {
            entry.task.recordFailed()
        } finally {
            lock.withLock {
                running = null
                // A failed promotion must not strand later Tasks.
                while (running == null && waiting.isNotEmpty()) {
                    start(waiting.remove(waiting.keys.first())!!)
                }
            }
        }
    }
}
