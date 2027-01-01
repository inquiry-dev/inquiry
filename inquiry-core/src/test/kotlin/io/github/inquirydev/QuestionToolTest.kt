package io.github.inquirydev

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QuestionToolTest {
    @get:Rule val directory = TemporaryFolder()

    @Test(timeout = 10000)
    fun expiryAndCancellationStopOnlyTheirOwnWaitAndDiscardTheRemainingBatch() = runBlocking {
        val writes = AtomicInteger()
        val client = ToolModelClient { request, emit ->
            if (request.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("ask", "ask_user", """{"prompt":"Which week?"}""")))
                emit(ModelOutput.Call(ToolCall("write", "write", "{}")))
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }), directory.root)
        inquiry.tools.register("write", "Write notes", "{}") { JsonPrimitive(writes.incrementAndGet()) }
        val request = TaskRequest("Prepare notes", "local")
        val cancelled = inquiry.submit(request)
        val first = cancelled.state.first { it.pendingQuestion != null }.pendingQuestion!!
        assertTrue(inquiry.cancel(cancelled.id))
        assertEquals(TaskResult.Cancelled, cancelled.awaitResult())
        assertEquals(AnswerResult.NoLongerPending, cancelled.answer(first.id, "Monday"))

        val expired = inquiry.submit(request.copy(questionTimeoutMillis = 300))
        assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.QuestionExpired), expired.awaitResult())
        val saved = requireNotNull(inquiry.record(expired.id))
        assertNull(saved.pendingQuestion)
        val second = saved.steps.single().userQuestions.single()
        assertEquals(AnswerResult.NoLongerPending, expired.answer(second.id, "Tuesday"))
        assertEquals(0, writes.get())

        val live = inquiry.submit(request)
        val third = live.state.first { it.pendingQuestion != null }.pendingQuestion!!
        assertEquals(AnswerResult.NoLongerPending, live.answer(first.id, "Monday"))
        assertEquals(AnswerResult.Applied, live.answer(third.id, "Friday"))
        assertTrue(live.awaitResult() is TaskResult.Completed)
        assertEquals(1, writes.get())
    }

    @Test(timeout = 5000)
    fun truncatedBatchCannotOpenAQuestionAndInvalidPromptsCannotSupplyAnAnswer() = runBlocking {
        val requests = mutableListOf<ModelRequest>()
        val client = ToolModelClient { input, emit ->
            requests += input
            if (input.instruction == "truncated") {
                emit(ModelOutput.Call(ToolCall("q", "ask_user", """{"prompt":"Week?"}""")))
                emit(ModelOutput.Call(ToolCall("broken", "other", "{")))
            } else if (input.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("number", "ask_user", """{"prompt":1}""")))
                emit(ModelOutput.Call(ToolCall("blank", "ask_user", """{"prompt":" "}""")))
                emit(ModelOutput.Call(ToolCall("forged", "ask_user", """{"prompt":"Week?","answer":"Yes"}""")))
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        val truncated = inquiry.submit(TaskRequest("truncated", "local"))
        assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure), truncated.awaitResult())
        assertTrue(truncated.state.value.steps.single().toolCallIds.isEmpty())
        val invalid = inquiry.submit(TaskRequest("invalid", "local"))
        assertTrue(invalid.awaitResult() is TaskResult.Completed)
        assertEquals(List(3) { "Invalid arguments" }, requests.last().history.map { it.result.error })
        assertTrue(requests.last().history.all { it.userAnswer == null })
        assertTrue(invalid.state.value.steps.all { it.userQuestions.isEmpty() })
    }

    @Test
    fun hostToolsCannotReplaceOrRemoveTheQuestionTool() {
        val inquiry = Inquiry(mapOf("local" to { error("No model call") }))
        assertThrows(IllegalArgumentException::class.java) {
            inquiry.tools.register("ask_user", "Override", "{}") { JsonPrimitive("yes") }
        }
        assertEquals(false, inquiry.tools.remove("ask_user"))
    }

    @Test(timeout = 10000)
    fun questionsHaveNoDefaultDeadlineAndReusedCallIdsStayScopedToTheirStep() = runBlocking {
        val client = ToolModelClient { input, emit ->
            when (input.history.size) {
                0 -> emit(ModelOutput.Call(ToolCall("q", "ask_user", """{"prompt":"Week?"}""")))
                1 -> emit(ModelOutput.Call(ToolCall("q", "ask_user", """{"prompt":"Format?"}""")))
                else -> emit(ModelOutput.Text(input.history.joinToString(" ") { it.userAnswer!!.text }))
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }), directory.root)
        val task = inquiry.submit(TaskRequest("Notes", "local"))
        val first = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
        assertEquals(Long.MAX_VALUE, first.expiresAtEpochMillis)
        val events = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
        assertEquals(AnswerResult.Applied, task.answer(first.id, "Monday"))
        val second = task.state.first { it.step == 2 && it.pendingQuestion != null }.pendingQuestion!!
        assertEquals("Format?", second.prompt)
        assertNotEquals(first.id, second.id)
        assertEquals(AnswerResult.NoLongerPending, task.answer(first.id, "old"))
        assertEquals(AnswerResult.Applied, task.answer(second.id, "PDF"))
        assertEquals("Monday PDF", (task.awaitResult() as TaskResult.Completed).text)
        val answers = listOf(UserAnswer(first.id, "Monday"), UserAnswer(second.id, "PDF"))
        assertEquals(
            listOf(TaskEvent.QuestionAnswered(answers[0], "q", 1), TaskEvent.QuestionAnswered(answers[1], "q", 2)),
            events.await().filterIsInstance<TaskEvent.QuestionAnswered>(),
        )
        val steps = requireNotNull(inquiry.record(task.id)).steps
        assertEquals(listOf(listOf("q"), listOf("q"), emptyList()), steps.map { it.toolCallIds })
        assertEquals(answers, steps.flatMap { it.userAnswers })
    }

    @Test(timeout = 10000)
    fun completeResponsePausesAtQuestionBeforeLaterCallsAndReturnsADirectAnswer() = runBlocking {
        val emitted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val requests = mutableListOf<ModelRequest>()
        val writes = AtomicInteger()
        val ask = ToolCall("week-id", "ask_user", """{"prompt":"Which week?"}""")
        val client = ToolModelClient { request, emit ->
            requests += request
            if (request.history.isEmpty()) {
                emit(ModelOutput.Call(ask))
                emitted.complete(Unit)
                finish.await()
                emit(ModelOutput.Call(ToolCall("write-id", "write", "{}")))
                emit(ModelOutput.Call(ToolCall("send-id", "send", "{}")))
            } else {
                emit(ModelOutput.Text("Done"))
            }
            TokenUsage(2, 1)
        }
        val inquiry = Inquiry(mapOf("script" to { client }), directory.root)
        inquiry.tools.register("write", "Write notes", "{}") { JsonPrimitive(writes.incrementAndGet()) }
        inquiry.tools.register("send", "Send notes", "{}", Approval.Required) { error("Requires approval") }
        val task = inquiry.submit(TaskRequest("Prepare notes", "script"))
        emitted.await()
        assertNull(task.state.value.pendingQuestion)
        assertTrue(task.state.value.steps.single().toolCallIds.isEmpty())
        val events = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
        finish.complete(Unit)

        val state = task.state.first { it.pendingQuestion != null || it.result != null }
        assertEquals("Wait for the model's call", "week-id", state.pendingQuestion?.toolCallId)
        val question = requireNotNull(state.pendingQuestion)
        assertNotEquals(question.id, question.toolCallId)
        assertEquals("Which week?", question.prompt)
        assertEquals(question, inquiry.record(task.id)?.pendingQuestion)
        assertEquals(listOf(ask.id), state.steps.single().toolCallIds)
        assertEquals(0, writes.get())
        assertEquals(1, requests.size)
        assertEquals(1, requests.first().tools.count { it.name == ask.name })
        val screen = requireNotNull(inquiry.get(task.id))
        assertEquals(AnswerResult.NoLongerPending, task.respond(question.id, ApprovalDecision.Allow()))
        assertEquals(AnswerResult.Applied, screen.answer(question.id, "Yes, send"))
        val approval = task.state.first { it.pendingApproval != null }.pendingApproval!!
        assertEquals(AnswerResult.NoLongerPending, task.respond(question.id, ApprovalDecision.Allow()))
        assertEquals(AnswerResult.Applied, task.respond(approval.id, ApprovalDecision.Reject))
        assertEquals(AnswerResult.NoLongerPending, task.answer(question.id, "Again"))
        assertEquals(TaskResult.Completed("Done", emptyList(), emptyList(), 2, TokenUsage(4, 2)), task.awaitResult())
        assertEquals(1, writes.get())
        val history = requests.last().history
        assertEquals(ask, history.first().call)
        assertNull(history.first().result.value)
        assertEquals(JsonPrimitive(1), history[1].result.value)
        assertEquals("Rejected", history[2].result.error)
        val answer = UserAnswer(question.id, "Yes, send")
        assertEquals(listOf(answer, null, null), history.map { it.userAnswer })
        val updates = events.await().filterIsInstance<TaskEvent.Tool>().filter { it.toolCallId == ask.id }
        assertEquals(listOf(
            TaskEvent.Tool.Call(1, ask), TaskEvent.QuestionAsked(question, 1),
            TaskEvent.QuestionAnswered(answer, ask.id, 1), TaskEvent.Tool.Result(1, ask.id, ToolResult()),
        ), updates)
        assertEquals(listOf(answer), inquiry.record(task.id)?.steps?.first()?.userAnswers)
    }
}
