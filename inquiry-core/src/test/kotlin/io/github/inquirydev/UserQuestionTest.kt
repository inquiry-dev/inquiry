package io.github.inquirydev

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UserQuestionTest {
    @get:Rule val directory = TemporaryFolder()

    @Test(timeout = 10000)
    fun aSavedQuestionPausesTheScriptUntilAReconnectedScreenAnswers() = runBlocking {
        val start = CompletableDeferred<Unit>()
        val dependentOperations = AtomicInteger()
        val client = QuestionModelClient { _, askUser, emit ->
            start.await()
            val answer = askUser("Which week?")
            dependentOperations.incrementAndGet()
            emit("Preparing notes for ${answer.text}.")
            TokenUsage(2, 5)
        }
        val inquiry = Inquiry(mapOf("scripted" to { client }), directory.root)
        val original = inquiry.submit(TaskRequest("Prepare notes", "scripted"))
        val asked = CompletableDeferred<TaskEvent.QuestionAsked>()
        val events = async(start = CoroutineStart.UNDISPATCHED) {
            original.events.onEach { if (it is TaskEvent.QuestionAsked) asked.complete(it) }.toList()
        }
        start.complete(Unit)

        val event = asked.await()
        assertEquals("Which week?", event.question.prompt)
        assertNotEquals(event.toolCallId, event.question.id)
        val snapshot = inquiry.record(original.id)
        assertEquals(event.question, snapshot?.pendingQuestion)
        assertEquals(listOf(event.toolCallId), snapshot?.steps?.single()?.toolCallIds)
        val restored = requireNotNull(inquiry.get(original.id))
        assertEquals(event.question, restored.state.value.pendingQuestion)
        assertEquals(event.question, (restored.observe().first() as TaskEvent.Snapshot).pendingQuestion)
        val interrupted = requireNotNull(Inquiry(mapOf("scripted" to { client }), directory.root).get(original.id))
        assertTrue(interrupted.state.value.isInterrupted)
        assertEquals(event.question, interrupted.state.value.pendingQuestion)
        assertEquals(AnswerResult.NoLongerPending, interrupted.answer(event.question.id, "Last week"))
        assertEquals(0, dependentOperations.get())
        assertNull(restored.state.value.result)

        assertEquals(AnswerResult.Applied, restored.answer(event.question.id, "This week"))
        assertEquals("Preparing notes for This week.", (restored.awaitResult() as TaskResult.Completed).text)
        assertEquals(1, dependentOperations.get())
        val answered = events.await().filterIsInstance<TaskEvent.QuestionAnswered>().single()
        assertEquals(event.toolCallId, answered.toolCallId)
        assertEquals(UserAnswer(event.question.id, "This week"), answered.answer)
        assertNull(inquiry.record(original.id)?.pendingQuestion)
        assertEquals(listOf(answered.answer), inquiry.record(original.id)?.steps?.single()?.userAnswers)
        assertEquals(listOf(event.question), inquiry.record(original.id)?.steps?.single()?.userQuestions)
    }

    @Test(timeout = 10000)
    fun twoScreensCanAnswerOnceAndAnOldButtonCannotAnswerTheNextQuestion() = runBlocking {
        val client = QuestionModelClient { _, askUser, emit ->
            val week = askUser("Which week?")
            val format = askUser("Which format?")
            emit("${week.text} as ${format.text}")
            TokenUsage(1, 3)
        }
        val inquiry = Inquiry(mapOf("scripted" to { client }), directory.root)
        val task = inquiry.submit(TaskRequest("Prepare notes", "scripted"))
        val otherScreen = requireNotNull(inquiry.get(task.id))
        val first = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
        val events = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
        val ready = CompletableDeferred<Unit>()
        val replies = listOf(task to "This week", otherScreen to "Last week").map { (screen, answer) ->
            async(Dispatchers.Default) {
                ready.await()
                screen.answer(first.id, answer) to answer
            }
        }
        ready.complete(Unit)
        val results = replies.map { it.await() }
        val winningAnswer = results.single { it.first == AnswerResult.Applied }.second
        assertEquals(1, results.count { it.first == AnswerResult.NoLongerPending })

        val second = task.state.first { it.pendingQuestion?.id?.let { id -> id != first.id } == true }
            .pendingQuestion!!
        assertEquals("Which format?", second.prompt)
        assertEquals(AnswerResult.NoLongerPending, otherScreen.answer(first.id, "Old reply"))
        assertEquals(AnswerResult.Applied, otherScreen.answer(second.id, "PDF"))
        assertEquals("$winningAnswer as PDF", (task.awaitResult() as TaskResult.Completed).text)
        val answers = listOf(UserAnswer(first.id, winningAnswer), UserAnswer(second.id, "PDF"))
        assertEquals(answers, events.await().filterIsInstance<TaskEvent.QuestionAnswered>().map { it.answer })
        assertEquals(answers, inquiry.record(task.id)?.steps?.single()?.userAnswers)
    }

    @Test(timeout = 5000)
    fun anExpiredQuestionCannotResumeTheTask() = runBlocking {
        val start = CompletableDeferred<Unit>()
        val dependentOperations = AtomicInteger()
        val client = QuestionModelClient { _, askUser, _ ->
            start.await()
            askUser("Which week?")
            dependentOperations.incrementAndGet()
            TokenUsage(1, 2)
        }
        val inquiry = Inquiry(mapOf("scripted" to { client }), directory.root)
        val task = inquiry.submit(TaskRequest("Prepare notes", "scripted", questionTimeoutMillis = 500))
        val events = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
        start.complete(Unit)
        assertEquals(
            TaskResult.Failed(TaskResult.Failed.Reason.QuestionExpired),
            withTimeoutOrNull(2000) { task.awaitResult() },
        )
        val updates = events.await()
        val question = updates.filterIsInstance<TaskEvent.QuestionAsked>().single().question
        assertEquals(AnswerResult.NoLongerPending, task.answer(question.id, "This week"))
        assertEquals(0, dependentOperations.get())
        assertNull(inquiry.record(task.id)?.pendingQuestion)
        assertTrue(updates.none { it is TaskEvent.QuestionAnswered })
    }

    @Test(timeout = 5000)
    fun cancellingAWaitingTaskRejectsLaterAnswersWithoutResumingTheModel() = runBlocking {
        val dependentOperations = AtomicInteger()
        val client = QuestionModelClient { _, askUser, _ ->
            askUser("Which week?")
            dependentOperations.incrementAndGet()
            TokenUsage(1, 2)
        }
        val inquiry = Inquiry(mapOf("scripted" to { client }), directory.root)
        val task = inquiry.submit(TaskRequest("Prepare notes", "scripted"))
        val question = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
        val events = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
        assertTrue("Cancellation applies while the Task is waiting", inquiry.cancel(task.id))
        assertEquals(AnswerResult.NoLongerPending, task.answer(question.id, "This week"))
        assertEquals(TaskResult.Cancelled, task.awaitResult())
        assertEquals(listOf(TaskEvent.Finished(TaskResult.Cancelled, 1)), events.await())
        assertEquals(0, dependentOperations.get())
        assertNull(inquiry.record(task.id)?.pendingQuestion)
        assertEquals(TaskResult.Cancelled, inquiry.record(task.id)?.result)
    }

    @Test(timeout = 10000)
    fun anAnswerRacingCancellationIsRecordedOnlyIfItWinsTheWait() = runBlocking {
        val client = QuestionModelClient { _, askUser, _ ->
            askUser("Which week?")
            // Until cancellation, keep the Task live even if the reply wins.
            CompletableDeferred<Unit>().await()
            error("The cancelled script continued")
        }
        val inquiry = Inquiry(mapOf("scripted" to { client }), directory.root)
        repeat(8) {
            val task = inquiry.submit(TaskRequest("Prepare notes", "scripted"))
            val question = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
            val events = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
            val ready = CompletableDeferred<Unit>()
            val reply = async(Dispatchers.Default) {
                ready.await()
                task.answer(question.id, "This week")
            }
            val cancellation = async(Dispatchers.Default) {
                ready.await()
                inquiry.cancel(task.id)
            }
            ready.complete(Unit)
            assertTrue(cancellation.await())
            val expected = when (reply.await()) {
                AnswerResult.Applied -> listOf(UserAnswer(question.id, "This week"))
                AnswerResult.NoLongerPending -> emptyList()
            }
            assertEquals(TaskResult.Cancelled, task.awaitResult())
            val updates = events.await()
            assertEquals(expected, updates.filterIsInstance<TaskEvent.QuestionAnswered>().map { it.answer })
            assertEquals(TaskEvent.Finished(TaskResult.Cancelled, 1), updates.filterIsInstance<TaskEvent.Finished>().single())
            assertEquals(expected, inquiry.record(task.id)?.steps?.single()?.userAnswers)
            assertEquals(AnswerResult.NoLongerPending, task.answer(question.id, "Last week"))
        }
    }
}
