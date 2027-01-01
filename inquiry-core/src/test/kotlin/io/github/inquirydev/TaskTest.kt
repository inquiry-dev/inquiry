package io.github.inquirydev

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskTest {
    @Test
    fun requiresAtLeastOneModelClient() {
        assertThrows(IllegalArgumentException::class.java) { Inquiry(emptyMap()) }
    }

    @Test(timeout = 5000)
    fun selectedClientCompletesEachTaskWithItsOwnStableId() = runBlocking {
        val inquiry = Inquiry(
            mapOf(
                "other" to { error("Wrong client") },
                "local" to {
                    ModelClient { instruction, emit ->
                        emit("Reply to ")
                        emit(instruction)
                        TokenUsage(3, 5)
                    }
                },
            ),
        )
        val request = TaskRequest(instruction = "hello", modelClientId = "local")
        val task = inquiry.submit(request)
        val id = task.id
        assertTrue(id.isNotBlank())
        assertEquals(
            TaskResult.Completed(
                text = "Reply to hello",
                unconfirmedActions = emptyList(),
                fileIds = emptyList(),
                steps = 1,
                usage = TokenUsage(3, 5),
            ),
            task.awaitResult(),
        )
        assertEquals(id, task.id)
        val second = inquiry.submit(request)
        assertNotEquals(id, second.id)
        assertEquals(task.awaitResult(), second.awaitResult())
    }

    @Test(timeout = 5000)
    fun modelFailuresAreResultsAndNeverSwitchClients() = runBlocking {
        var fallbackCalled = false
        val inquiry = Inquiry(
            mapOf(
                "fallback" to {
                    fallbackCalled = true
                    ModelClient { _, _ -> TokenUsage(0, 0) }
                },
                "broken" to { error("Factory unavailable") },
                "interrupted" to {
                    ModelClient { _, emit ->
                        emit("Partial")
                        error("Connection lost")
                    }
                },
            ),
        )

        suspend fun runWith(id: String) = inquiry.submit(TaskRequest("hello", id)).awaitResult()

        assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientMissing), runWith("unknown"))
        val failure = TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure)
        assertEquals(failure, runWith("broken"))
        assertEquals(failure, runWith("interrupted"))
        assertFalse(fallbackCalled)
    }

    @Test(timeout = 5000)
    fun orderedDeltasReachObserversWhileTheResultIsPending() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val start = CompletableDeferred<Unit>()
        val firstDelta = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val client = ModelClient { _, emit ->
            ready.complete(Unit)
            start.await()
            emit("Hi")
            finish.await()
            emit(" there")
            TokenUsage(1, 2)
        }
        val task = Inquiry(mapOf("local" to { client })).submit(TaskRequest("Greet", "local"))
        ready.await()
        assertEquals(TaskEvent.Snapshot(1, ""), task.observe().firstOrNull())
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { task.awaitResult() }
        val stream = async(start = CoroutineStart.UNDISPATCHED) {
            task.events.onEach { if (it == TaskEvent.TextDelta("Hi")) firstDelta.complete(Unit) }.toList()
        }
        val observed = async(start = CoroutineStart.UNDISPATCHED) { task.observe().toList() }
        start.complete(Unit)
        firstDelta.await()
        assertFalse(waiting.isCompleted)
        finish.complete(Unit)

        val deltas = listOf(
            TaskEvent.TextDelta("Hi"),
            TaskEvent.TextDelta(" there"),
            TaskEvent.Finished(waiting.await()),
        )
        assertEquals(deltas, stream.await())
        assertEquals(listOf(TaskEvent.Snapshot(1, "")) + deltas, observed.await())
    }

    @Test(timeout = 5000)
    fun subscribedScreenSeesTheStepBeforeItsTextAndCanReopenTheFinishedTask() = runBlocking {
        val allowCreation = CountDownLatch(1)
        val inquiry = Inquiry(mapOf("local" to {
            check(allowCreation.await(3, TimeUnit.SECONDS))
            ModelClient { _, emit ->
                emit("Hello")
                TokenUsage(1, 1)
            }
        }))
        val task = inquiry.submit(TaskRequest("Greet", "local"))
        val live = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
        allowCreation.countDown()
        val end = TaskEvent.Finished(task.awaitResult())

        assertEquals(listOf(TaskEvent.Step(1), TaskEvent.TextDelta("Hello"), end), live.await())
        assertTrue(task.events.toList().isEmpty())
        assertEquals(listOf(TaskEvent.Snapshot(1, "Hello"), end), task.observe().toList())
    }
}
