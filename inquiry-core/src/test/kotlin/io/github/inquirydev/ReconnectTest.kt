package io.github.inquirydev

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReconnectTest {
    @get:Rule val directory = TemporaryFolder()

    @Test(timeout = 5000)
    fun aFailedInitialSaveEndsTheTaskBeforeTheModelCanRun() = runBlocking {
        val calls = AtomicInteger()
        val inquiry = Inquiry(mapOf("local" to {
            calls.incrementAndGet()
            error("Should not have started")
        }), directory.newFile())
        val task = inquiry.submit(TaskRequest("Greet", "local"))
        val failure = TaskResult.Failed(TaskResult.Failed.Reason.RecordUnavailable)
        assertEquals(failure, withTimeoutOrNull(2000) { task.awaitResult() })
        assertEquals(failure, inquiry.get(task.id)?.state?.value?.result)
        assertNull(inquiry.record(task.id))
        assertEquals(0, calls.get())
    }

    @Test(timeout = 5000)
    fun openingAnUnfinishedRecordShowsAPassiveSnapshotAndNeverRestartsTheModel() = runBlocking {
        val calls = AtomicInteger()
        val partial = CompletableDeferred<Unit>()
        val stop = CompletableDeferred<Unit>()
        fun open() = Inquiry(mapOf("local" to {
            calls.incrementAndGet()
            ModelClient { _, emit ->
                emit("Partial")
                partial.complete(Unit)
                stop.await()
                error("private client detail")
            }
        }), directory.root)

        val task = open().submit(TaskRequest("Greet", "local"))
        partial.await()
        val detached = requireNotNull(open().get(task.id))
        val observed = withTimeoutOrNull(500) { detached.observe().toList() }
        stop.complete(Unit)
        val failed = task.awaitResult()
        assertEquals(listOf(TaskEvent.Snapshot(1, "Partial")), observed)
        assertNull(detached.state.value.result)
        assertTrue(detached.state.value.isInterrupted)
        assertTrue(detached.events.toList().isEmpty())
        assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure), failed)
        val restored = requireNotNull(open().get(task.id))
        assertEquals(failed, restored.awaitResult())
        assertEquals("Partial", restored.state.value.text)
        assertEquals(listOf(1, 1), restored.observe().toList().map { it.stepId })
        assertEquals(1, calls.get())
    }

    @Test(timeout = 5000)
    fun savedProgressAndCompletionCanBeReadWithNoOriginalClient() = runBlocking {
        val start = CountDownLatch(1)
        val partial = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val request = TaskRequest("Say hello", "local")
        val inquiry = Inquiry(mapOf("local" to {
            calls.incrementAndGet()
            check(start.await(3, TimeUnit.SECONDS))
            ModelClient { _, emit ->
                emit("Hello ")
                partial.complete(Unit)
                finish.await()
                emit("世界")
                TokenUsage(2, 3)
            }
        }), directory.root)
        fun reopen() = Inquiry(mapOf("another" to {
            calls.incrementAndGet()
            error("A lookup must not create a client")
        }), directory.root)

        val task = inquiry.submit(request)
        val events = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
        start.countDown()
        partial.await()
        val progress = reopen().record(task.id)
        finish.complete(Unit)
        val result = task.awaitResult()
        assertNotNull("Saved text should be readable before the model finishes", progress)
        assertEquals("Hello ", progress!!.steps.single().text)
        assertNull(progress.result)
        val saved = requireNotNull(reopen().record(task.id))
        assertEquals(task.id, saved.id)
        assertEquals(request, saved.request)
        assertEquals("Hello 世界", saved.steps.single().text)
        assertEquals(result, saved.result)
        val live = events.await()
        val step = live.filterIsInstance<TaskEvent.Step>().single()
        assertEquals(step.stepId, saved.steps.single().stepId)
        assertEquals(listOf(step.stepId, step.stepId), live.filterIsInstance<TaskEvent.TextDelta>().map { it.stepId })
        val restored = requireNotNull(reopen().get(task.id))
        assertEquals(task.id, restored.id)
        assertEquals(result, restored.awaitResult())
        assertEquals(task.state.value, restored.state.value)
        assertTrue(restored.events.toList().isEmpty())
        assertEquals(listOf(TaskEvent.Snapshot(1, "Hello 世界"), TaskEvent.Finished(result)), restored.observe().toList())
        assertEquals(1, calls.get())
    }

    @Test(timeout = 5000)
    fun twoScreensCanReconnectAcrossASnapshotWhileTheTaskRunsOnce() = runBlocking {
        val calls = AtomicInteger()
        val first = CompletableDeferred<Unit>()
        val snapshot = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val client = ModelClient { _, emit ->
            calls.incrementAndGet()
            emit("A")
            first.complete(Unit)
            snapshot.await()
            emit("B")
            second.complete(Unit)
            finish.await()
            emit("C")
            TokenUsage(1, 3)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        val task = inquiry.submit(TaskRequest("alphabet", "local"))
        first.await()
        assertNull(inquiry.get("unknown"))
        val other = requireNotNull(inquiry.get(task.id))
        assertEquals(task.id, other.id)
        assertEquals(TaskEvent.Snapshot(1, "A"), other.observe().first())
        val changes = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
        val screen = async(start = CoroutineStart.UNDISPATCHED) {
            other.observe().onEach {
                if (it is TaskEvent.Snapshot) {
                    snapshot.complete(Unit)
                    second.await() // New text arrives while this screen is rendering the snapshot.
                }
            }.toList()
        }
        second.await()
        val reconnected = requireNotNull(inquiry.get(task.id))
        val resumed = async(start = CoroutineStart.UNDISPATCHED) { reconnected.observe().toList() }
        val partial = reconnected.state.value
        finish.complete(Unit)
        val result = task.awaitResult()
        val end = TaskEvent.Finished(result)
        val updates = listOf(TaskEvent.TextDelta("B"), TaskEvent.TextDelta("C"), end)
        assertEquals(updates, changes.await())
        assertEquals(listOf(TaskEvent.Snapshot(1, "A")) + updates, screen.await())
        assertEquals(listOf(TaskEvent.Snapshot(1, "AB"), TaskEvent.TextDelta("C"), end), resumed.await())
        assertEquals("AB", partial.text)
        assertEquals(1, partial.step)
        assertNull(partial.result)
        assertEquals("ABC", other.state.value.text)
        assertEquals(result, other.state.value.result)
        assertEquals(1, calls.get())
    }
}
