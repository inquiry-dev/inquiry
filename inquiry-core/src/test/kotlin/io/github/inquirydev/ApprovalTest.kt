package io.github.inquirydev

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApprovalTest {
    @get:Rule val directory = TemporaryFolder()
    @get:Rule val interrupted = TemporaryFolder()

    private val request = TaskRequest("Update notes", "local")
    private val edit = ToolCall("change", "edit", """{"note":"Draft"}""")
    private val writes = AtomicInteger()
    private val history = mutableListOf<ToolExchange>()

    private fun inquiry(vararg calls: ToolCall) = Inquiry(mapOf("local" to {
        ToolModelClient { input, emit ->
            if (input.history.isEmpty()) calls.forEach { emit(ModelOutput.Call(it)) }
            else history.addAll(input.history)
            TokenUsage(1, 1)
        }
    }), directory.root)

    private suspend fun TaskHandle.pending(): ApprovalRequest {
        val value = state.first { it.pendingApproval != null || it.result != null }
        return requireNotNull(value.pendingApproval) { "Expected approval before completion, got ${value.result}" }
    }

    @Test(timeout = 10000)
    fun followUpRequiresFreshApprovalAndOnlyHandlerTimeCountsAgainstTheToolTimeout() = runBlocking {
        val inquiry = inquiry(edit, edit.copy(id = "again"))
        inquiry.tools.register(
            "edit", "Edit", "{}", Approval.Required("Replace note", ApprovalScope.Task), timeoutMillis = 100,
        ) {
            JsonPrimitive(writes.incrementAndGet())
        }
        val first = inquiry.submit(request)
        val grant = first.pending()
        delay(250)
        assertEquals(AnswerResult.Applied, first.respond(grant.id, ApprovalDecision.Allow(ApprovalScope.Task)))
        assertTrue(first.awaitResult() is TaskResult.Completed)
        assertEquals(2, writes.get())
        val child = (inquiry.followUp(first.id, request) as FollowUpResult.Started).task
        val fresh = child.pending()
        assertNotEquals(grant.id, fresh.id)
        assertEquals(AnswerResult.NoLongerPending, child.respond(grant.id, ApprovalDecision.Allow()))
        assertEquals(AnswerResult.Applied, child.respond(fresh.id, ApprovalDecision.Reject))
        assertTrue(child.awaitResult() is TaskResult.Completed)
        assertTrue(history.takeLast(2).all { it.result.rejected })
        assertEquals(2, writes.get())
    }

    @Test(timeout = 10000)
    fun totalDeadlineAndCancellationCloseApprovalAndReleaseTheQueue() = runBlocking {
        val inquiry = inquiry(edit)
        inquiry.tools.register("edit", "Edit", "{}", Approval.Required, timeoutMillis = 100) {
            JsonPrimitive(writes.incrementAndGet())
        }
        val first = inquiry.submit(request.copy(limits = TaskLimits(totalTimeoutMillis = 1000)))
        val expired = first.pending()
        val second = inquiry.submit(request)
        val last = inquiry.submit(request.copy(disabledHostTools = setOf("edit")))
        assertTrue(second.state.value.isQueued)
        assertEquals(TaskResult.LimitReached, first.awaitResult())
        assertEquals(AnswerResult.NoLongerPending, first.respond(expired.id, ApprovalDecision.Allow()))
        val cancelled = second.pending()
        assertTrue(inquiry.cancel(second.id))
        assertEquals(AnswerResult.NoLongerPending, second.respond(cancelled.id, ApprovalDecision.Allow()))
        assertEquals(TaskResult.Cancelled, second.awaitResult())
        assertTrue(last.awaitResult() is TaskResult.Completed)
        assertNull(inquiry.record(first.id)?.pendingApproval)
        assertNull(inquiry.record(second.id)?.pendingApproval)
        assertEquals(0, writes.get())
    }

    @Test(timeout = 10000)
    fun onlyOneScreenCanApproveTheSavedRequestAndOnceDoesNotCoverTheNextCall() = runBlocking {
        val inquiry = inquiry(edit, edit.copy(id = "again"))
        inquiry.tools.register("edit", "Update note", "{}", Approval.Required("Replace the draft")) {
            JsonPrimitive(writes.incrementAndGet())
        }
        val task = inquiry.submit(request)
        val first = task.pending()
        assertNotEquals(edit.id, first.id)
        assertEquals("Replace the draft", first.message)
        assertEquals(ApprovalScope.Once, first.maximum)
        assertEquals(Long.MAX_VALUE, first.expiresAtEpochMillis)
        assertEquals(first, inquiry.record(task.id)?.pendingApproval)
        assertEquals(first, (task.observe().first() as TaskEvent.Snapshot).pendingApproval)
        assertEquals(AnswerResult.NoLongerPending, task.answer(first.id, "yes"))
        assertEquals(AnswerResult.NoLongerPending, task.respond(edit.id, ApprovalDecision.Allow()))
        assertEquals(0, writes.get())
        val screen = requireNotNull(inquiry.get(task.id))
        val other = async { screen.respond(first.id, ApprovalDecision.Allow()) }
        val reply = task.respond(first.id, ApprovalDecision.Allow())
        assertEquals(setOf(AnswerResult.Applied, AnswerResult.NoLongerPending), setOf(reply, other.await()))
        val second = task.pending()
        assertNotEquals(first.id, second.id)
        assertEquals(AnswerResult.NoLongerPending, task.respond(first.id, ApprovalDecision.Allow()))
        assertEquals(1, writes.get())
        val events = async(start = CoroutineStart.UNDISPATCHED) { task.events.toList() }
        assertEquals(AnswerResult.Applied, task.respond(second.id, ApprovalDecision.Reject))
        assertTrue(task.awaitResult() is TaskResult.Completed)
        assertEquals(listOf(
            TaskEvent.ApprovalResolved(second.id, ApprovalDecision.Reject, second.toolCallId, 1),
            TaskEvent.Tool.Result(1, second.toolCallId, ToolResult(error = "Rejected", rejected = true)),
        ), events.await().filterIsInstance<TaskEvent.Tool>())
        assertEquals(1, writes.get())
        assertNull(inquiry.record(task.id)?.pendingApproval)
        assertEquals(listOf(null, "Rejected"), history.map { it.result.error })
        assertTrue(history.all { it.userAnswer == null })
    }

    @Test(timeout = 10000)
    fun rejectionIsScopedToThisTaskAndEquivalentArgumentsWithoutLeakingThePrompt() = runBlocking {
        val first = edit.copy(arguments = """{"note":"Draft","page":1}""")
        val same = edit.copy(arguments = """{ "page":1, "note": "Draft" }""")
        val inquiry = inquiry(first, *(1..3).map { same.copy(id = "repeat-$it") }.toTypedArray(),
            edit.copy(id = "other", arguments = """{"note":"Final","page":1}"""))
        inquiry.tools.register("edit", "Update note", "{}", Approval.Required { "Overwrite " + it["note"] }) {
            JsonPrimitive(writes.incrementAndGet())
        }
        val task = inquiry.submit(request)
        val prompt = task.pending()
        assertEquals("Overwrite \"Draft\"", prompt.message)
        assertEquals(AnswerResult.Applied, task.respond(prompt.id, ApprovalDecision.Reject))
        val next = task.pending()
        assertEquals("other", next.toolCallId)
        assertEquals(AnswerResult.Applied, task.respond(next.id, ApprovalDecision.Allow()))
        assertTrue(task.awaitResult() is TaskResult.Completed)
        assertEquals(1, writes.get())
        assertEquals(List(4) { "Rejected" } + null, history.map { it.result.error })
        assertTrue(history.take(4).all { it.result.value == null && it.result.rejected && it.userAnswer == null })
        val fresh = inquiry.submit(request)
        assertEquals("change", fresh.pending().toolCallId)
        assertTrue(inquiry.cancel(fresh.id))
    }

    @Test(timeout = 10000)
    fun cancellationAndExpiryInvalidateButtonsButOnlyExpiryReturnsARejection() = runBlocking {
        val inquiry = inquiry(edit, edit.copy(id = "retry"))
        inquiry.tools.register("edit", "Update note", "{}", Approval.Required) {
            JsonPrimitive(writes.incrementAndGet())
        }
        val cancelled = inquiry.submit(request)
        val old = cancelled.pending()
        assertTrue(inquiry.cancel(cancelled.id))
        assertEquals(TaskResult.Cancelled, cancelled.awaitResult())
        assertEquals(AnswerResult.NoLongerPending, cancelled.respond(old.id, ApprovalDecision.Allow()))
        assertNull(inquiry.record(cancelled.id)?.pendingApproval)
        assertTrue(history.isEmpty())
        val stopped = requireNotNull(inquiry.traces.get(cancelled.id))
        assertEquals(SpanStatus.Cancelled, stopped.spans.single { it.waitReason == WaitReason.Approval }.status)
        assertEquals(SpanStatus.Cancelled, stopped.spans.single { it.operation == SpanOperation.Tool }.status)

        val expiring = inquiry.submit(request.copy(approvalTimeoutMillis = 400))
        val pending = expiring.pending()
        assertTrue(pending.expiresAtEpochMillis < Long.MAX_VALUE)
        assertTrue(expiring.awaitResult() is TaskResult.Completed)
        assertEquals(AnswerResult.NoLongerPending, expiring.respond(pending.id, ApprovalDecision.Allow()))
        assertNull(inquiry.record(expiring.id)?.pendingApproval)
        assertEquals(List(2) { ToolResult(error = "Rejected", rejected = true) }, history.map { it.result })
        assertEquals(0, writes.get())
        val trace = requireNotNull(inquiry.traces.get(expiring.id))
        val approval = trace.spans.single { it.waitReason == WaitReason.Approval }
        assertEquals(SpanError.ApprovalExpired, approval.error)
        assertEquals(trace.callKey(pending.toolCallId), approval.toolCallId)
        assertEquals(SpanError.Rejected, trace.spans.first { it.id == approval.parentId }.error)
        assertFalse(trace.toString().contains(pending.message))
    }

    @Test(timeout = 10000)
    fun alwaysSurvivesReopeningAndRevocationTakesEffectAtTheNextDispatch() = runBlocking {
        fun open(maximum: ApprovalScope = ApprovalScope.Always) = inquiry(edit).apply {
            tools.register("edit", "Edit", "{}", Approval.Required("Replace note", maximum)) {
                JsonPrimitive(writes.incrementAndGet())
            }
        }
        val inquiry = open()
        val first = inquiry.submit(request)
        val prompt = first.pending()
        assertEquals(ApprovalScope.Always, prompt.maximum)
        assertEquals(AnswerResult.Applied, first.respond(prompt.id, ApprovalDecision.Allow(ApprovalScope.Always)))
        assertTrue(first.awaitResult() is TaskResult.Completed)
        val reopened = open()
        val grants = reopened.authorizations.list()
        assertEquals(listOf("edit"), grants.map { it.toolName })
        assertNull(grants.single().taskId)
        assertTrue(reopened.submit(request).awaitResult() is TaskResult.Completed)
        assertEquals(2, writes.get())

        val stricter = open(ApprovalScope.Once)
        val limited = stricter.submit(request)
        val once = limited.pending()
        val invalid = runCatching { limited.respond(once.id, ApprovalDecision.Allow(ApprovalScope.Task)) }
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
        assertEquals(once, limited.state.value.pendingApproval)
        assertTrue(stricter.cancel(limited.id))

        assertTrue(reopened.authorizations.revoke(grants.single().id))
        assertTrue(inquiry.authorizations.list().isEmpty())
        val revoked = inquiry.submit(request)
        assertEquals("edit", revoked.pending().toolName)
        assertTrue(inquiry.cancel(revoked.id))
        assertEquals(2, writes.get())
    }

    @Serializable
    data class Edit(val note: String)

    @Test(timeout = 10000)
    fun taskPermissionCoversFurtherEditsUntilRevokedAndNeverCrossesTasks() = runBlocking {
        val inquiry = inquiry(edit, edit.copy(id = "second"), edit.copy(id = "third"))
        val observed = mutableListOf<Authorization>()
        inquiry.tools.register<Edit, Unit>("edit", "Edit", Approval.Required(ApprovalScope.Task) { "Edit draft" }) {
            val grant = inquiry.authorizations.list().single()
            observed += grant
            if (writes.incrementAndGet() == 2) inquiry.authorizations.revoke(grant.id)
        }
        val task = inquiry.submit(request)
        val first = task.pending()
        assertEquals(ApprovalScope.Task, first.maximum)
        val invalid = runCatching { task.respond(first.id, ApprovalDecision.Allow(ApprovalScope.Always)) }
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
        val allowTask = ApprovalDecision.Allow(ApprovalScope.Task)
        assertEquals(AnswerResult.Applied, task.respond(first.id, allowTask))
        val next = task.pending()
        assertEquals("third", next.toolCallId)
        assertEquals(listOf(task.id, task.id), observed.map { it.taskId })
        assertEquals(AnswerResult.Applied, task.respond(next.id, allowTask))
        assertTrue(task.awaitResult() is TaskResult.Completed)
        assertEquals(3, writes.get())
        assertTrue(inquiry.authorizations.list().isEmpty())
        val fresh = inquiry.submit(request)
        assertEquals("change", fresh.pending().toolCallId)
        assertTrue(inquiry.cancel(fresh.id))
    }

    @Test(timeout = 10000)
    fun replacingAnOfferedToolCannotTransferItsPendingApproval() = runBlocking {
        val inquiry = inquiry(edit)
        fun register(message: String) {
            inquiry.tools.register("edit", "Edit", "{}", Approval.Required(message, ApprovalScope.Always)) {
                JsonPrimitive(writes.incrementAndGet())
            }
        }
        register("Edit a draft")
        val old = inquiry.submit(request)
        val pending = old.pending()
        val reopened = requireNotNull(inquiry(edit).get(old.id))
        assertEquals(pending, reopened.state.value.pendingApproval)
        assertEquals(AnswerResult.NoLongerPending, reopened.respond(pending.id, ApprovalDecision.Allow()))
        assertTrue(inquiry.tools.remove("edit"))
        register("Publish a draft")
        assertEquals(AnswerResult.NoLongerPending, old.respond(pending.id, ApprovalDecision.Allow(ApprovalScope.Always)))
        assertTrue(inquiry.authorizations.list().isEmpty())
        assertTrue(old.awaitResult() is TaskResult.Completed)
        assertEquals(0, writes.get())
        val fresh = inquiry.submit(request)
        assertEquals("Publish a draft", fresh.pending().message)
        assertTrue(inquiry.cancel(fresh.id))
        assertEquals(0, writes.get())
    }

    @Test(timeout = 10000)
    fun cancellingAnApprovalReleasesTheQueueAndClearsInterruptedWaits() = runBlocking {
        val owner = inquiry(edit)
        owner.tools.register("edit", "Edit note", "{}", Approval.Required) {
            JsonPrimitive(writes.incrementAndGet())
        }
        val first = owner.submit(request)
        val pending = first.pending()
        val next = owner.submit(request)
        assertEquals(listOf(next.id), owner.queue().map { it.id })
        val copy = interrupted.root
        directory.root.copyRecursively(copy)
        val reopened = Inquiry(mapOf("local" to { error("Must remain passive") }), copy)
        assertEquals(pending, reopened.record(first.id)?.pendingApproval)
        assertTrue(owner.cancel(first.id))
        assertEquals(AnswerResult.NoLongerPending, first.respond(pending.id, ApprovalDecision.Allow()))
        assertEquals(TaskResult.Cancelled, first.awaitResult())
        assertNull(owner.record(first.id)?.pendingApproval)
        val promoted = next.pending()
        assertNotEquals(promoted.id, pending.id)
        assertEquals(AnswerResult.Applied, next.respond(promoted.id, ApprovalDecision.Allow()))
        assertTrue(next.awaitResult() is TaskResult.Completed)
        assertEquals(1, writes.get())
        assertTrue(reopened.cancel(first.id))
        assertNull(reopened.record(first.id)?.pendingApproval)
    }
}
