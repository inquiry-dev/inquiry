package io.github.inquirydev

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TraceTest {
    @get:Rule val directory = TemporaryFolder()

    private val request = TaskRequest("private instruction", "local")
    private val models = mapOf("local" to { ModelClient { _, emit ->
        emit("private reply")
        TokenUsage(3, 7)
    } })

    @Test(timeout = 5000)
    fun completedTraceSurvivesReopeningWithoutSubscribers() = runBlocking {
        val store = directory.newFolder()
        val task = Inquiry(models, store).submit(request)
        assertTrue(task.awaitResult() is TaskResult.Completed)
        val copy = directory.newFolder()
        store.copyRecursively(copy)
        val reopened = Inquiry(models, copy)
        val trace = requireNotNull(reopened.traces.get(task.id)) { "Missing completed Trace" }
        assertEquals(task.id, trace.taskId)
        assertFalse(trace.incomplete)
        val root = trace.spans.single { it.parentId == null }
        val step = trace.spans.single { it.operation == SpanOperation.Step }
        val model = trace.spans.single { it.operation == SpanOperation.Model }
        assertEquals(root.id, step.parentId)
        assertEquals(step.id, model.parentId)
        assertEquals(reopened.record(task.id)!!.steps.single().stepId, model.stepId)
        assertEquals("local", model.modelClientId)
        assertEquals(TokenUsage(3, 7), model.usage)
        assertTrue(trace.spans.all { it.status == SpanStatus.Succeeded && it.startedAtEpochMillis > 0 &&
            requireNotNull(it.durationMillis) >= 0 })
        assertFalse(trace.toString().contains("private"))
    }

    @Test(timeout = 10000)
    fun resumedRetryCountsThePartialAttemptBeforeDispatchingTools() = runBlocking {
        val store = directory.newFolder()
        val copy = directory.newFolder()
        var attempts = 0
        val retryStarted = CompletableDeferred<Unit>()
        val client = ToolModelClient { _, emit ->
            if (++attempts == 1) {
                emit(ModelOutput.Text("Incomplete"))
                emit(ModelOutput.Call(ToolCall("discard", "save", "{}")))
                throw PartialModelResponseException(TokenUsage(65, 30))
            }
            retryStarted.complete(Unit)
            awaitCancellation()
        }
        var effects = 0
        val original = Inquiry(mapOf("local" to { client }), store)
        original.tools.register("save", "Save", "{}") { effects++; null }
        val task = original.submit(request.copy(limits = TaskLimits(maxTokens = 100)))
        try {
            retryStarted.await()
            store.copyRecursively(copy)
        } finally {
            original.cancel(task.id)
            task.awaitResult()
        }

        val resumedClient = ToolModelClient { _, emit ->
            emit(ModelOutput.Call(ToolCall("new", "save", "{}")))
            TokenUsage(3, 2)
        }
        val reopened = Inquiry(mapOf("local" to { resumedClient }), copy)
        reopened.tools.register("save", "Save", "{}") { effects++; null }
        val resumed = requireNotNull(reopened.resume(task.id))
        assertEquals(TaskResult.LimitReached, resumed.awaitResult())
        assertEquals(0, effects)
        assertEquals("", resumed.state.value.text)
        val spans = reopened.traces.get(task.id)!!.spans
        assertEquals(SpanStatus.Succeeded, spans.single { it.waitReason == WaitReason.Retry }.status)
        val attemptsSeen = spans.filter { it.operation == SpanOperation.Model }
        assertEquals(listOf(TokenUsage(65, 30), null, TokenUsage(3, 2)), attemptsSeen.map { it.usage })
        assertEquals(listOf(1, 2, 3), attemptsSeen.map { it.attempt })
    }

    @Test(timeout = 10000)
    fun retryQuestionAndChildOperationsMatchEventsAndSavedSteps() = runBlocking {
        val start = CompletableDeferred<Unit>()
        var calls = 0
        val client = ToolModelClient { _, emit ->
            start.await()
            when (++calls) {
                1 -> {
                    emit(ModelOutput.Text("private partial reply"))
                    throw PartialModelResponseException()
                }
                2 -> {
                    emit(ModelOutput.Call(ToolCall("question", "ask_user", """{"prompt":"private question"}""")))
                    emit(ModelOutput.Call(ToolCall("private id", "read", """{"key":"private value"}""")))
                }
            }
            TokenUsage(4, 2)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        var effects = 0
        inquiry.tools.register("read", "private description", "{}") {
            withToolSpan(ToolOperation.Database) { effects++ }
            withToolSpan(ToolOperation.Network) { throw ToolFailure("private error") }
        }
        val task = inquiry.submit(request)
        val events = async(start = CoroutineStart.UNDISPATCHED) { task.observe().toList() }
        start.complete(Unit)
        val question = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
        assertEquals(AnswerResult.Applied, task.answer(question.id, "private reply"))
        assertTrue(task.awaitResult() is TaskResult.Completed)
        assertEquals(1, effects)
        val trace = requireNotNull(inquiry.traces.get(task.id))
        val models = trace.spans.filter { it.operation == SpanOperation.Model }
        assertEquals(listOf(1, 2, 1), models.map { it.attempt })
        assertEquals(SpanError.PartialResponse, models.first().error)
        assertEquals(listOf(null, TokenUsage(4, 2), TokenUsage(4, 2)), models.map { it.usage })
        val waits = trace.spans.filter { it.operation == SpanOperation.Wait }
        assertEquals(listOf(WaitReason.Retry, WaitReason.Question), waits.map { it.waitReason })
        assertTrue(waits.first().durationMillis!! >= 90)
        val tools = trace.spans.filter { it.operation == SpanOperation.Tool }
        val callsSeen = events.await().filterIsInstance<TaskEvent.Tool.Call>()
        assertEquals(callsSeen.map { it.toolCallId }, inquiry.record(task.id)!!.steps[1].toolCallIds)
        assertEquals(callsSeen.map { it.stepId to trace.callKey(it.toolCallId) }, tools.map { it.stepId to it.toolCallId })
        assertEquals(tools.first().id, waits.last().parentId)
        assertEquals("read", tools.last().toolName)
        assertEquals(SpanError.ToolFailure, tools.last().error)
        val children = trace.spans.filter { it.parentId == tools.last().id }
        assertEquals(listOf(ToolOperation.Database, ToolOperation.Network), children.map { it.toolOperation })
        assertEquals(listOf(SpanStatus.Succeeded, SpanStatus.Failed), children.map { it.status })
        assertFalse(trace.toString().contains("private"))
    }

    @Test(timeout = 10000)
    fun interruptionAndQueueCancellationNeverInferOrRepeatAnEffect() = runBlocking {
        val arrived = CompletableDeferred<Unit>()
        var effects = 0
        val client = ToolModelClient { _, emit ->
            emit(ModelOutput.Call(ToolCall("once", "save", "{}")))
            TokenUsage(2, 1)
        }
        val store = directory.newFolder()
        val inquiry = Inquiry(mapOf("local" to { client }), store)
        inquiry.tools.register("save", "Save", "{}") {
            effects++
            arrived.complete(Unit)
            awaitCancellation()
        }
        val first = inquiry.submit(request)
        arrived.await()
        val next = inquiry.submit(request)
        val live = async(start = CoroutineStart.UNDISPATCHED) { inquiry.traces.observe(first.id).toList() }
        val copy = directory.newFolder()
        try {
            assertEquals(next.id, inquiry.queue().single().id)
            store.copyRecursively(copy)
        } finally {
            inquiry.cancel(next.id)
            inquiry.cancel(first.id)
        }
        assertEquals(TaskResult.Cancelled, first.awaitResult())
        assertEquals(TaskResult.Cancelled, next.awaitResult())
        val queued = requireNotNull(inquiry.traces.get(next.id)) { "Missing queue Trace" }
        assertEquals(WaitReason.Queue, queued.spans.last().waitReason)
        assertEquals(SpanStatus.Cancelled, queued.spans.last().status)
        val updates = live.await()
        assertEquals(SpanStatus.Running, updates.first().spans.last().status)
        assertEquals(SpanStatus.Cancelled, updates.last().spans.first().status)
        assertEquals(SpanStatus.Interrupted, updates.last().spans.last().status)
        val reopened = Inquiry(models, copy)
        reopened.traces.retention = TraceRetention(maxAgeMillis = 1, maxTasks = 1)
        delay(10)
        assertEquals(WaitReason.Queue, reopened.traces.get(next.id)!!.spans.last().waitReason)
        val interrupted = requireNotNull(reopened.traces.get(first.id))
        assertTrue(interrupted.incomplete)
        assertEquals(SpanStatus.Interrupted, interrupted.spans.last().status)
        assertEquals(null, interrupted.spans.last().durationMillis)
        assertEquals(null, reopened.record(first.id)!!.result)
        reopened.traces.retention = TraceRetention()
        assertTrue(reopened.cancel(first.id))
        assertEquals(SpanStatus.Cancelled, reopened.traces.get(first.id)!!.spans.first().status)
        assertEquals(SpanStatus.Interrupted, reopened.traces.get(first.id)!!.spans.last().status)
        assertEquals(1, effects)
    }

    @Test(timeout = 10000)
    fun aFailedReceiverOrTraceWriteMarksAGapWithoutBreakingTaskStorage() = runBlocking {
        val store = directory.newFolder()
        val inquiry = Inquiry(models, store)
        val first = inquiry.submit(request)
        assertTrue(first.awaitResult() is TaskResult.Completed)
        val failure = runCatching {
            inquiry.traces.observe(first.id).collect { error("private receiver failure") }
        }
        assertTrue(failure.isFailure)
        assertTrue("Receiver gap was lost", inquiry.traces.get(first.id)!!.incomplete)
        assertTrue(inquiry.record(first.id)?.result is TaskResult.Completed)

        val blocked = directory.newFolder()
        // The Host App's Task store is writable, its dedicated diagnostics directory isn't.
        blocked.resolve("traces").writeText("occupied")
        val other = Inquiry(models, blocked)
        val task = other.submit(request)
        val result = task.awaitResult()
        assertTrue(result is TaskResult.Completed)
        assertTrue(other.traces.get(task.id)!!.incomplete)
        assertEquals(result, other.record(task.id)?.result)
        val copy = directory.newFolder()
        blocked.copyRecursively(copy)
        val reopened = Inquiry(models, copy)
        assertTrue(reopened.traces.get(task.id)!!.incomplete)
        assertEquals(result, reopened.record(task.id)?.result)
    }

    @Test(timeout = 20000)
    fun rotationAndExplicitDeletionRespectTheTaskBoundary() = runBlocking {
        val memory = Inquiry(models)
        assertEquals(604800000L, memory.traces.retention.maxAgeMillis)
        suspend fun Inquiry.finished(): String = submit(request).also {
            assertTrue(it.awaitResult() is TaskResult.Completed)
        }.id
        val ids = List(101) { memory.finished() }
        assertTrue("Oldest of 101 completed Tasks survived", memory.traces.get(ids.first()) == null)
        assertTrue(memory.traces.get(ids[1]) != null)
        assertTrue(memory.record(ids.first()) != null)

        val store = directory.newFolder()
        val inquiry = Inquiry(models, store)
        inquiry.traces.retention = TraceRetention(maxTasks = 1)
        val a = inquiry.finished()
        val b = inquiry.finished()
        assertEquals(null, inquiry.traces.get(a))
        assertTrue(inquiry.traces.delete(b))
        assertTrue(inquiry.record(b) != null)
        val c = inquiry.finished()
        inquiry.traces.clear()
        assertTrue(inquiry.record(c) != null)
        val d = inquiry.finished()
        assertTrue(inquiry.delete(d))
        assertEquals(null, inquiry.get(d))
        val e = inquiry.finished()
        inquiry.traces.retention = TraceRetention(maxAgeMillis = 10)
        delay(30)
        assertEquals(null, inquiry.traces.get(e))
        inquiry.traces.retention = TraceRetention(enabled = false)
        val f = inquiry.finished()
        val copy = directory.newFolder()
        store.copyRecursively(copy)
        val reopened = Inquiry(models, copy)
        for (id in listOf(a, b, c, d, e, f)) {
            assertEquals(null, reopened.traces.get(id))
            assertEquals(id != d, reopened.record(id) != null)
        }
    }

    @Test(timeout = 10000)
    fun deletionPreservesConversationHistoryAndNeverReissuesAFollowUp() = runBlocking {
        for (persist in listOf(false, true)) {
            val store = if (persist) directory.newFolder() else null
            val wait = CompletableDeferred<Unit>()
            val client = ToolModelClient { input, emit ->
                if (input.instruction == "C") wait.await()
                emit(ModelOutput.Text(input.instruction))
                TokenUsage(1, 1)
            }
            val factories = mapOf("local" to { client })
            val inquiry = Inquiry(factories, store)
            val a = inquiry.submit(request.copy(instruction = "A"))
            assertTrue(a.awaitResult() is TaskResult.Completed)
            val b = (inquiry.followUp(a.id, request.copy(instruction = "B")) as FollowUpResult.Started).task
            assertTrue(b.awaitResult() is TaskResult.Completed)
            val c = (inquiry.followUp(b.id, request.copy(instruction = "C")) as FollowUpResult.Started).task
            try {
                assertEquals(a.conversationId, b.conversationId)
                assertEquals(a.conversationId, c.conversationId)
                assertEquals(listOf(a.id, b.id, c.id), listOf(a, b, c).map { inquiry.traces.get(it.id)?.taskId })
                assertTrue(inquiry.traces.delete(b.id))
                assertFalse("Live C still needs B's history", inquiry.delete(b.id))
                assertFalse("Live C cannot be deleted", inquiry.delete(c.id))
                assertEquals(FollowUpResult.NotLatest(c.id), inquiry.followUp(a.id, request))
                wait.complete(Unit)
                assertTrue(c.awaitResult() is TaskResult.Completed)
                assertFalse("C still needs A's history", inquiry.delete(a.id))
                assertTrue(inquiry.traces.get(a.id) != null)
                assertTrue(inquiry.delete(c.id))
                assertEquals(null, inquiry.traces.get(c.id))

                val reopened = if (store == null) inquiry else {
                    val copy = directory.newFolder()
                    store.copyRecursively(copy)
                    Inquiry(factories, copy)
                }
                assertEquals(null, reopened.get(c.id))
                assertEquals(null, reopened.traces.get(b.id))
                assertEquals(FollowUpResult.Unavailable, reopened.followUp(b.id, request))
                assertEquals(FollowUpResult.Unavailable, reopened.followUp(a.id, request))
                assertTrue(reopened.delete(b.id))
                assertEquals(FollowUpResult.Unavailable, reopened.followUp(a.id, request))
                assertTrue(reopened.delete(a.id))
            } finally {
                wait.complete(Unit)
                inquiry.cancel(c.id)
            }
        }
    }

    @Test(timeout = 10000)
    fun timeoutRefusalAndPublicErrorHaveDistinctCategoriesEvenWithIdenticalText() = runBlocking {
        val client = ToolModelClient { input, emit ->
            if (input.history.isEmpty()) {
                for (name in listOf("slow", "refuse", "fail")) {
                    emit(ModelOutput.Call(ToolCall(name, name, "{}")))
                }
            }
            TokenUsage(5, 3)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        inquiry.tools.register<Unit, Unit>("slow", "Slow", timeoutMillis = 80) { awaitCancellation() }
        inquiry.tools.register("refuse", "Refuse", "{}") { throw ToolRejection() }
        inquiry.tools.register("fail", "Fail", "{}") { throw ToolFailure("Tool timed out") }
        val task = inquiry.submit(request.copy(limits = TaskLimits(maxSteps = 2)))
        assertEquals(TaskResult.LimitReached, task.awaitResult())
        val spans = inquiry.traces.get(task.id)!!.spans
        assertEquals(SpanStatus.LimitReached, spans.first().status)
        assertEquals(TokenUsage(5, 3), spans.last().usage)
        assertEquals(
            listOf(SpanError.ToolTimeout, SpanError.Rejected, SpanError.ToolFailure),
            spans.filter { it.operation == SpanOperation.Tool }.map { it.error },
        )
    }

    @Test(timeout = 10000)
    fun deletingLiveDiagnosticsLeavesTheQuestionAnswerableAndStopsRecording() = runBlocking {
        val client = QuestionModelClient { _, ask, _ ->
            ask("private question")
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }), directory.root)
        val task = inquiry.submit(request)
        try {
            val question = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
            val snapshot = inquiry.traces.observe(task.id).first()
            assertEquals(WaitReason.Question, snapshot.spans.last().waitReason)
            assertFalse(inquiry.traces.get(task.id)!!.incomplete)
            assertFalse(inquiry.delete(task.id))
            assertTrue(inquiry.traces.delete(task.id))
            assertEquals(AnswerResult.Applied, task.answer(question.id, "private answer"))
            assertTrue(task.awaitResult() is TaskResult.Completed)
            assertEquals(null, inquiry.traces.get(task.id))
            assertEquals("private answer", inquiry.record(task.id)!!.steps.single().userAnswers.single().text)
        } finally {
            inquiry.cancel(task.id)
        }
    }
}
