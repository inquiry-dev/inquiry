package io.github.inquirydev

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskQueueTest {
    @get:Rule val directory = TemporaryFolder()

    private val calls = CopyOnWriteArrayList<String>()
    private val started = Channel<String>(Channel.UNLIMITED)
    private val release = CompletableDeferred<Unit>()
    private val scripted = ModelClient { instruction, emit ->
        calls.add(instruction)
        started.send(instruction)
        if (instruction == "first") release.await()
        emit(instruction)
        TokenUsage(1, 1)
    }

    private fun Inquiry.submit(name: String) = submit(TaskRequest(name, "local"))

    @Test(timeout = 5000)
    fun modelCancellationCallbackCanInspectTheQueue() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val observed = CompletableDeferred<List<String>?>()
        lateinit var inquiry: Inquiry
        val client = ModelClient { instruction, _ ->
            if (instruction == "first") {
                suspendCancellableCoroutine<Unit> { continuation ->
                    continuation.invokeOnCancellation {
                        // A synchronous cancellation handler must be able to call back into Inquiry.
                        observed.complete(runBlocking {
                            withTimeoutOrNull(1000) { inquiry.queue().map { it.id } }
                        })
                    }
                    ready.complete(Unit)
                }
            }
            TokenUsage(1, 1)
        }
        inquiry = Inquiry(mapOf("local" to { client }))
        val first = inquiry.submit(TaskRequest("first", "local"))
        ready.await()
        val second = inquiry.submit(TaskRequest("second", "local"))
        assertTrue(inquiry.cancel(first.id))
        assertEquals(TaskResult.Cancelled, first.awaitResult())
        assertTrue(second.awaitResult() is TaskResult.Completed)
        assertEquals(listOf(second.id), observed.await())
    }

    @Test(timeout = 5000)
    fun separateClientsInOneProcessTakeTurnsAndKeepTheirOwnRecords() = runBlocking {
        val factories = mapOf("local" to { scripted })
        val owner = Inquiry(factories)
        val other = Inquiry(factories)
        val durable = Inquiry(factories, directory.root)
        val first = owner.submit("first")
        assertEquals("first", started.receive())
        val second = other.submit("second")
        val third = durable.submit("third")
        try {
            assertEquals(listOf(second.id), other.queue().map { it.id })
            assertEquals(listOf(third.id), durable.queue().map { it.id })
            assertTrue(owner.queue().isEmpty())
            assertNull(owner.record(second.id))
            assertFalse(other.cancel(first.id))
            assertFalse(durable.cancel(second.id))
            assertEquals(listOf("first"), calls)
        } finally {
            release.complete(Unit)
            listOf(first, second, third).forEach { it.awaitResult() }
        }
        assertEquals(listOf("first", "second", "third"), calls)
    }

    @Test(timeout = 5000)
    fun cancellationDuringAHostToolPreventsTheNextModelStep() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val client = ToolModelClient { request, emit ->
            calls.add(request.instruction)
            if (request.instruction == "tool" && request.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("one", "wait", "{}")))
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        inquiry.tools.register("wait", "Wait for a reply", "{}") {
            // A handler may finish its current operation even when the Task has been cancelled.
            withContext(NonCancellable) {
                waiting.complete(Unit)
                release.await()
            }
            null
        }
        val task = inquiry.submit("tool")
        waiting.await()
        val next = inquiry.submit("next")
        try {
            assertTrue(inquiry.cancel(task.id))
            assertEquals(listOf(next.id), inquiry.queue().map { it.id })
        } finally {
            release.complete(Unit)
        }
        assertEquals(TaskResult.Cancelled, task.awaitResult())
        assertTrue(next.awaitResult() is TaskResult.Completed)
        assertEquals(listOf("tool", "next"), calls)
        assertEquals(listOf("one"), inquiry.record(task.id)?.steps?.single()?.toolCallIds)
    }

    @Test(timeout = 5000)
    fun savedTasksCanBeCancelledWithoutRestartingThem() = runBlocking {
        val store = directory.newFolder()
        val copy = directory.newFolder()
        val inquiry = Inquiry(mapOf("local" to { scripted }), store)
        val first = inquiry.submit("first")
        assertEquals("first", started.receive())
        val second = inquiry.submit("second")
        val third = inquiry.submit("third")
        try {
            assertEquals(listOf(second.id, third.id), inquiry.queue().map { it.id })
            // Capture a quiescent store as a whole, with no live execution in the copy.
            store.copyRecursively(copy)
        } finally {
            release.complete(Unit)
            listOf(first, second, third).forEach { it.awaitResult() }
        }

        val reopened = Inquiry(mapOf("local" to { scripted }), copy)
        assertEquals(listOf(second.id, third.id), reopened.queue().map { it.id })
        assertTrue(reopened.cancel(second.id))
        assertTrue(reopened.cancel(first.id))
        assertFalse(reopened.cancel(second.id))
        assertFalse(reopened.cancel("missing"))
        assertEquals(TaskResult.Cancelled, reopened.get(second.id)?.awaitResult())
        assertEquals(TaskResult.Cancelled, reopened.record(first.id)?.result)
        assertEquals("new", (reopened.submit("new").awaitResult() as TaskResult.Completed).text)
        assertEquals(listOf(third.id), reopened.unfinished().map { it.id })
        assertTrue(requireNotNull(reopened.get(third.id)).state.value.isQueued)
        assertEquals(listOf("first", "second", "third", "new"), calls)
    }

    @Test(timeout = 15000)
    fun cancellationAndCompletionShareOneOutcomeAcrossHandlesAndSavedRecords() = runBlocking {
        val other = Inquiry(mapOf("local" to { scripted }), directory.root)
        repeat(12) { trial ->
            val ready = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val client = ModelClient { _, emit ->
                emit("done")
                // Simulate a final model response that can arrive even after cancellation.
                withContext(NonCancellable) {
                    ready.complete(Unit)
                    finish.await()
                }
                TokenUsage(1, 1)
            }
            val inquiry = Inquiry(mapOf("local" to { client }), directory.root)
            val task = inquiry.submit("race")
            ready.await()
            val events = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
            // Force each ordering once, then release both contenders together.
            val cancelled = when (trial) {
                0 -> other.cancel(task.id).also { finish.complete(Unit) }
                1 -> {
                    finish.complete(Unit)
                    task.awaitResult()
                    other.cancel(task.id)
                }
                else -> async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    finish.await()
                    other.cancel(task.id)
                }.also { finish.complete(Unit) }.await()
            }
            val result = task.awaitResult()
            if (trial == 0) assertTrue(cancelled)
            if (trial == 1) assertFalse(cancelled)
            val completed = TaskResult.Completed("done", emptyList(), emptyList(), 1, TokenUsage(1, 1))
            assertEquals(if (cancelled) TaskResult.Cancelled else completed, result)
            assertEquals(listOf(TaskEvent.Finished(result, 1)), events.await())
            assertEquals(result, task.state.value.result)
            assertEquals(result, other.record(task.id)?.result)
            assertEquals(result, other.get(task.id)?.awaitResult())
            assertFalse(inquiry.cancel(task.id))
        }
    }

    @Test(timeout = 5000)
    fun cancellingTheRunningTaskStopsItsModelAndAdvancesTheQueue() = runBlocking {
        val inquiry = Inquiry(mapOf("local" to { scripted }), directory.root)
        val first = inquiry.submit("first")
        assertEquals("first", started.receive())
        val next = inquiry.submit("next")
        val screen = async(start = CoroutineStart.UNDISPATCHED) { first.events.toList() }
        screen.cancelAndJoin()
        assertNull(first.state.value.result)
        val events = async(start = CoroutineStart.UNDISPATCHED) { first.events.toList() }
        try {
            assertTrue(inquiry.cancel(first.id))
            assertEquals(TaskResult.Cancelled, first.awaitResult())
            assertEquals(listOf(TaskEvent.Finished(TaskResult.Cancelled, 1)), events.await())
            assertEquals(TaskResult.Cancelled, inquiry.record(first.id)?.result)
            assertEquals("next", (next.awaitResult() as TaskResult.Completed).text)
            assertFalse(inquiry.cancel(next.id))
        } finally {
            release.complete(Unit)
        }
    }

    @Test(timeout = 5000)
    fun cancellingTheMiddleTaskRemovesOnlyThatTaskBeforeItStarts() = runBlocking {
        val inquiry = Inquiry(mapOf("local" to { scripted }), directory.root)
        val first = inquiry.submit("first")
        assertEquals("first", started.receive())
        val middle = inquiry.submit("middle")
        val last = inquiry.submit("last")
        val events = async(start = CoroutineStart.UNDISPATCHED) { middle.events.toList() }
        try {
            assertTrue(inquiry.cancel(middle.id))
            assertFalse(inquiry.cancel(middle.id))
            assertEquals(TaskResult.Cancelled, middle.awaitResult())
            assertEquals(listOf(TaskEvent.Finished(TaskResult.Cancelled, 0)), events.await())
            assertFalse(middle.state.value.isQueued)
            assertEquals(TaskResult.Cancelled, inquiry.record(middle.id)?.result)
            assertEquals(listOf(last.id), inquiry.queue().map { it.id })
            assertEquals(listOf(first.id, last.id), inquiry.unfinished().map { it.id })
        } finally {
            release.complete(Unit)
            first.awaitResult()
            last.awaitResult()
        }
        assertEquals(listOf("first", "last"), calls)
    }

    @Test(timeout = 5000)
    fun queuedAndRunningTasksSurviveReopeningWithoutRunningAgain() = runBlocking {
        fun open() = Inquiry(mapOf("local" to { scripted }), directory.root)
        val inquiry = open()
        val first = inquiry.submit("first")
        assertEquals("first", started.receive())
        val second = inquiry.submit("second")
        val third = inquiry.submit("third")
        try {
            val waiting = listOf(second.id, third.id)
            assertEquals(waiting, inquiry.queue().map { it.id })
            assertEquals(listOf(first.id) + waiting, inquiry.unfinished().map { it.id })
            val reopened = open()
            assertEquals(waiting, reopened.queue().map { it.id })
            assertEquals(listOf(false, true, true), reopened.unfinished().map { it.isQueued })
            assertTrue(requireNotNull(reopened.get(second.id)).state.value.isInterrupted)
            assertEquals(listOf("first"), calls)
        } finally {
            release.complete(Unit)
            listOf(first, second, third).forEach { it.awaitResult() }
        }
        assertTrue(open().unfinished().isEmpty())
        assertEquals(listOf("first", "second", "third"), calls)
    }

    @Test(timeout = 5000)
    fun onlyOneTaskRunsAtATimeInSubmissionOrder() = runBlocking {
        val inquiry = Inquiry(mapOf("local" to { scripted }))
        val first = inquiry.submit("first")
        assertEquals("first", started.receive())
        val second = inquiry.submit("second")
        val third = inquiry.submit("third")
        val overlap = withTimeoutOrNull(250) { started.receive() }
        release.complete(Unit)
        listOf(first, second, third).forEach { it.awaitResult() }
        assertNull("Another model call started before the first was released", overlap)
        assertEquals(listOf("first", "second", "third"), calls)
    }
}
