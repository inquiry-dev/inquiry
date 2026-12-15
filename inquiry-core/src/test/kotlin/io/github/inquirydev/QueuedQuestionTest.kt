package io.github.inquirydev

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QueuedQuestionTest {
    @get:Rule val directory = TemporaryFolder()

    @Test(timeout = 5000)
    fun totalDeadlineClosesTheQuestionBeforeModelCleanupAndAdvancesTheQueue() = runBlocking {
        val stopping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = QuestionModelClient { instruction, ask, _ ->
            if (instruction == "first") {
                try {
                    ask("Which week?")
                } finally {
                    withContext(NonCancellable) {
                        stopping.complete(Unit)
                        release.await()
                    }
                }
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }), directory.root)
        val request = TaskRequest(
            "first", "local", setOf("save"), questionTimeoutMillis = 30_000,
            limits = TaskLimits(totalTimeoutMillis = 500),
        )
        val task = inquiry.submit(request)
        val question = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
        val next = inquiry.submit(request.copy(instruction = "next"))
        try {
            stopping.await()
            assertEquals(listOf(next.id), inquiry.queue().map { it.id })
            assertEquals(AnswerResult.NoLongerPending, task.answer(question.id, "late"))
        } finally {
            release.complete(Unit)
        }
        assertEquals(TaskResult.LimitReached, task.awaitResult())
        val record = requireNotNull(inquiry.record(task.id))
        assertEquals(request, record.request)
        assertNull(record.pendingQuestion)
        assertTrue(record.steps.single().userAnswers.isEmpty())
        assertTrue(next.awaitResult() is TaskResult.Completed)
    }

    @Test(timeout = 5000)
    fun cancellationRejectsAnAnswerWhileTheModelIsStillStopping() = runBlocking {
        val stopping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = QuestionModelClient { _, ask, _ ->
            try {
                ask("Which week?")
            } finally {
                withContext(NonCancellable) {
                    stopping.complete(Unit)
                    release.await()
                }
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }), directory.root)
        val task = inquiry.submit(TaskRequest("first", "local"))
        val question = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
        val events = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
        try {
            assertTrue(inquiry.cancel(task.id))
            stopping.await()
            assertEquals(AnswerResult.NoLongerPending, task.answer(question.id, "late"))
        } finally {
            release.complete(Unit)
        }
        assertEquals(TaskResult.Cancelled, task.awaitResult())
        assertEquals(listOf(TaskEvent.Finished(TaskResult.Cancelled, 1)), events.await())
        assertTrue(inquiry.record(task.id)!!.steps.single().userAnswers.isEmpty())
    }

    @Test(timeout = 10000)
    fun cancellingAQuestionAdvancesOnlyTheLiveQueueAndClosesTheSavedWait() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val client = ToolModelClient { input, emit ->
            calls.add(input.instruction)
            if (input.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("week", "ask_user", """{"prompt":"Which week?"}""")))
            } else {
                emit(ModelOutput.Text(input.history.single().userAnswer!!.text))
            }
            TokenUsage(1, 1)
        }
        val factories = mapOf("local" to { client })
        val store = directory.newFolder()
        val copy = directory.newFolder()
        val owner = Inquiry(factories, store)
        val other = Inquiry(factories, store)
        val first = owner.submit(TaskRequest("first", "local"))
        val question = first.state.first { it.pendingQuestion != null }.pendingQuestion!!
        val events = async(start = CoroutineStart.UNDISPATCHED) { first.events.toList() }
        val second = other.submit(TaskRequest("second", "local"))
        assertEquals(listOf(second.id), owner.queue().map { it.id })
        assertEquals(listOf(first.id, second.id), other.unfinished().map { it.id })
        // Snapshot the quiescent store to exercise interrupted work without a live writer.
        store.copyRecursively(copy)
        assertTrue(other.cancel(first.id))
        assertEquals(TaskResult.Cancelled, first.awaitResult())
        assertEquals(listOf(TaskEvent.Finished(TaskResult.Cancelled, 1)), events.await())
        assertFalse(owner.cancel(first.id))
        assertNull(owner.record(first.id)!!.pendingQuestion)
        val next = second.state.first { it.pendingQuestion != null }.pendingQuestion!!
        assertNotEquals(question.id, next.id)
        assertEquals(AnswerResult.NoLongerPending, first.answer(question.id, "late"))
        assertEquals(AnswerResult.NoLongerPending, second.answer(question.id, "late"))
        assertEquals(AnswerResult.Applied, second.answer(next.id, "Friday"))
        assertEquals("Friday", (second.awaitResult() as TaskResult.Completed).text)
        assertTrue(owner.unfinished().isEmpty())

        val reopened = Inquiry(factories, copy)
        val interrupted = requireNotNull(reopened.get(first.id))
        val snapshot = interrupted.observe().toList().single() as TaskEvent.Snapshot
        assertEquals(question, snapshot.pendingQuestion)
        assertEquals(listOf("week"), snapshot.steps.single().toolCallIds)
        assertTrue(reopened.cancel(first.id))
        val saved = requireNotNull(reopened.record(first.id))
        assertEquals(TaskResult.Cancelled, saved.result)
        assertNull(saved.pendingQuestion)
        assertEquals(listOf(question), saved.steps.single().userQuestions)
        assertEquals(listOf(second.id), reopened.queue().map { it.id })
        assertEquals(listOf("first", "second", "second"), calls)
    }
}
