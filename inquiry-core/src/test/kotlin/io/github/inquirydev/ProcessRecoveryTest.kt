package io.github.inquirydev

import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProcessRecoveryTest {
    @get:Rule val directory = TemporaryFolder()

    @Test(timeout = 30_000)
    fun aQueuedFollowUpRetainsUnspecifiedAppScopeAfterRestart() = runBlocking {
        val root = directory.root
        val (id, parentId) = killWriter(root, "follow-up")
        val inquiry = Inquiry(mapOf("test" to { ToolModelClient { _, _ -> TokenUsage(1, 2) } }), root.resolve("records"))
        val queued = inquiry.queue().single()
        assertEquals(id, queued.id)
        assertEquals(parentId, queued.previousTaskId)
        assertNull(queued.request.allowedApps)
        assertTrue(requireNotNull(inquiry.resume(id)).awaitResult() is TaskResult.Completed)
        assertNull(requireNotNull(inquiry.record(id)).request.allowedApps)
    }

    @Test(timeout = 10_000)
    fun anUnversionedTaskWithoutExplicitTargetsStillResumesWithNoAllowedApps() = runBlocking {
        val id = UUID.randomUUID().toString()
        val legacy = TaskRecord(id, TaskRequest("Legacy", "test"), queueOrder = 1)
        directory.root.resolve("$id.json").writeText(Json.encodeToString(legacy))
        val inquiry = Inquiry(mapOf("test" to { ModelClient { _, _ -> TokenUsage(1, 2) } }), directory.root)
        assertTrue(requireNotNull(inquiry.resume(id)).awaitResult() is TaskResult.Completed)
        assertEquals(emptySet<String>(), requireNotNull(inquiry.record(id)).request.allowedApps)
    }

    @Test(timeout = 30_000)
    fun processDeathLeavesTheEffectUnknownAndReopeningDoesNotReplayIt() = runBlocking {
        val root = directory.root
        val (id, parkedQueueId) = killWriter(root, "effect")
        var modelStarts = 0
        val inquiry = Inquiry(mapOf("test" to {
            modelStarts++
            error("A read must not start the model")
        }), root.resolve("records"))
        val task = requireNotNull(inquiry.get(id))
        assertTrue(task.state.value.isInterrupted)
        val unknown = task.state.value.steps.single().exchanges.single().result
        assertTrue(unknown.interrupted)
        assertEquals("Interrupted: outcome unknown", unknown.error)
        assertEquals(listOf(parkedQueueId), inquiry.queue().map { it.id })
        assertEquals(setOf(id, parkedQueueId), inquiry.awaitingResume().map { it.id }.toSet())
        assertEquals(0, modelStarts)
        assertEquals("1", root.resolve("counter").readText())
    }

    @Test(timeout = 30_000)
    fun processDeathWhileAResumedNetworkTaskIsQueuedKeepsItsCheckpoint() = runBlocking {
        val root = directory.root
        val (id, fileId, remaining, activeId) = killWriter(root, "network")
        var modelCalls = 0
        val client = ToolModelClient { request, emit ->
            modelCalls++
            check(request.history.single().call.id == "file")
            check(request.history.single().result.error == null)
            emit(ModelOutput.Text("Recovered the file"))
            TokenUsage(3, 4)
        }
        val inquiry = Inquiry(mapOf("test" to { client }), root.resolve("records"))
        inquiry.tools.register("save_file", "Save the file", "{}") {
            increment(root)
            error("The saved tool must not execute again")
        }
        val task = requireNotNull(inquiry.get(id))
        assertTrue(task.state.value.isInterrupted)
        assertTrue(task.state.value.isQueued)
        assertEquals(TaskPauseReason.NetworkTimeout, task.state.value.pauseReason)
        assertEquals(setOf(activeId, id), inquiry.awaitingResume().map { it.id }.toSet())
        val record = requireNotNull(inquiry.record(id))
        assertEquals(NetworkCheckpoint(TokenUsage(2, 3), TokenUsage(2, 3), 0, listOf(fileId), remaining.toLong()),
            record.networkCheckpoint)
        assertEquals(0, modelCalls)
        val resumed = requireNotNull(inquiry.resume(id))
        val completed = resumed.awaitResult() as TaskResult.Completed
        assertEquals(TaskResult.Completed("Recovered the file", emptyList(), listOf(fileId), 2, TokenUsage(5, 7)), completed)
        assertEquals(listOf(activeId), inquiry.awaitingResume().map { it.id })
        assertEquals("1", root.resolve("counter").readText())
        assertEquals(1, modelCalls)
        val trace = requireNotNull(inquiry.traces.get(id))
        assertEquals(1, trace.spans.count { it.waitReason == WaitReason.Network })
        assertEquals(1, trace.spans.count { it.toolName == "save_file" })
    }

    @Test(timeout = 30_000)
    fun resumedTaskRunsNextAndTheUnknownEffectAndTraceSurvive() = runBlocking {
        val root = directory.root
        val (id, parkedQueueId) = killWriter(root, "effect")
        val running = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val seen = mutableListOf<String>()
        val client = ToolModelClient { request, emit ->
            seen += request.instruction
            if (request.instruction == "active") {
                running.complete(Unit)
                release.await()
            }
            if (request.instruction == "effect") {
                check(request.history.single().result.interrupted)
                check(request.history.single().call.id == "effect-1")
            }
            emit(ModelOutput.Text(request.instruction))
            TokenUsage(2, 3)
        }
        val inquiry = Inquiry(mapOf("test" to { client }), root.resolve("records"))
        inquiry.tools.register("count", "Increment the counter", "{}") {
            increment(root)
            null
        }
        val before = requireNotNull(inquiry.traces.get(id))
        val interruptedTool = before.spans.single { it.operation == SpanOperation.Tool }
        assertEquals(SpanStatus.Interrupted, interruptedTool.status)
        assertEquals(before.callKey("effect-1"), interruptedTool.toolCallId)

        val active = inquiry.submit(TaskRequest("active", "test"))
        try {
            running.await()
            val later = inquiry.submit(TaskRequest("later", "test"))
            val resumed = requireNotNull(inquiry.resume(id))
            assertSame(resumed, inquiry.resume(id))
            assertEquals(listOf(id, parkedQueueId, later.id), inquiry.queue().map { it.id })
            assertEquals(listOf("active"), seen)
            release.complete(Unit)
            assertTrue(active.awaitResult() is TaskResult.Completed)
            val result = resumed.awaitResult() as TaskResult.Completed
            assertEquals(TokenUsage(3, 5), result.usage)
            assertEquals("effect", result.text)
            assertTrue(later.awaitResult() is TaskResult.Completed)
            assertEquals(listOf("active", "effect", "later"), seen)
            assertEquals(listOf(parkedQueueId), inquiry.awaitingResume().map { it.id })
            assertEquals("1", root.resolve("counter").readText())
            val after = requireNotNull(inquiry.traces.get(id))
            assertEquals(id, after.taskId)
            assertEquals(interruptedTool, after.spans.first { it.id == interruptedTool.id })
            assertEquals(listOf(1, 2), after.spans.filter { it.operation == SpanOperation.Model }.map { it.stepId })
            assertEquals(SpanStatus.Succeeded, after.spans.first().status)
        } finally {
            release.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun deletingAnInterruptedTraceKeepsItDeletedWhenTheTaskResumesAndCancels() = runBlocking {
        val root = directory.root
        val (id) = killWriter(root, "effect")
        val started = CompletableDeferred<Unit>()
        val inquiry = Inquiry(mapOf("test" to {
            ModelClient { _, _ ->
                started.complete(Unit)
                awaitCancellation()
            }
        }), root.resolve("records"))

        assertTrue(inquiry.traces.delete(id))
        val task = requireNotNull(inquiry.resume(id))
        started.await()
        assertTrue(inquiry.cancel(id))
        assertEquals(TaskResult.Cancelled, task.awaitResult())
        assertNull(inquiry.traces.get(id))
        assertEquals("1", root.resolve("counter").readText())
    }

    @Test(timeout = 30_000)
    fun aMissingModelLeavesTheUnknownOutcomeReadable() = runBlocking {
        val root = directory.root
        val (id, queuedId) = killWriter(root, "effect")
        val inquiry = Inquiry(mapOf("other" to { error("Must not switch models") }), root.resolve("records"))
        inquiry.traces.retention = TraceRetention(maxTasks = 1)
        val task = requireNotNull(inquiry.resume(id))
        assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientMissing), task.awaitResult())
        assertTrue(requireNotNull(inquiry.record(id)).steps.single().exchanges.single().result.interrupted)
        assertEquals("1", root.resolve("counter").readText())
        val trace = requireNotNull(inquiry.traces.get(id))
        assertEquals(SpanStatus.Failed, trace.spans.first().status)
        assertEquals(SpanError.ModelClientMissing, trace.spans.first().error)
        assertEquals(SpanStatus.Interrupted, trace.spans.single { it.operation == SpanOperation.Tool }.status)
        assertTrue(trace.finishedAtEpochMillis != null)

        assertEquals(task.awaitResult(), requireNotNull(inquiry.resume(queuedId)).awaitResult())
        assertNull(inquiry.traces.get(id))
        assertEquals(SpanError.ModelClientMissing, inquiry.traces.get(queuedId)?.spans?.first()?.error)
        assertEquals(task.awaitResult(), inquiry.record(id)?.result)
    }

    @Test(timeout = 30_000)
    fun aRemovedToolAtASavedApprovalReturnsToolNotFound() = runBlocking {
        val root = directory.root
        val (id) = killWriter(root, "approval")
        val client = ToolModelClient { request, emit ->
            check(request.history.single().result.error == "Tool not found")
            emit(ModelOutput.Text("The tool is no longer installed."))
            TokenUsage(1, 2)
        }
        val inquiry = Inquiry(mapOf("test" to { client }), root.resolve("records"))
        val saved = requireNotNull(inquiry.get(id))
        assertTrue(saved.state.value.pendingApproval != null)
        val resumed = requireNotNull(inquiry.resume(id))
        assertTrue(resumed.awaitResult() is TaskResult.Completed)
        assertFalse(root.resolve("counter").exists())
    }

    @Test(timeout = 30_000)
    fun anOrdinaryApprovalCannotRestartTheTotalTimeoutAfterProcessDeath() = runBlocking {
        val root = directory.root
        val (id) = killWriter(root, "deadline")
        val inquiry = Inquiry(mapOf("test" to { ToolModelClient { _, _ -> TokenUsage(1, 2) } }), root.resolve("records"))
        inquiry.tools.register("count", "Increment the counter", "{}", Approval.Required) {
            increment(root)
            null
        }
        assertTrue(requireNotNull(inquiry.record(id)).pendingApproval != null)
        val task = requireNotNull(inquiry.resume(id))
        try {
            // At least 2.4 seconds of the four-second budget elapsed in the writer.
            assertEquals(TaskResult.LimitReached, withTimeoutOrNull(2_800) { task.awaitResult() })
            assertNull(task.state.value.pendingApproval)
            assertFalse(root.resolve("counter").exists())
        } finally {
            inquiry.cancel(id)
        }
    }

    @Test(timeout = 30_000)
    fun aRejectionSurvivesProcessDeathAtApprovalResolvedAndSuppressesEquivalentCalls() = runBlocking {
        val root = directory.root
        val (id) = killWriter(root, "reject")
        val client = ToolModelClient { request, _ ->
            check(request.history.map { it.call.id } == listOf("effect-1", "effect-2"))
            check(request.history.all { it.result == ToolResult(error = "Rejected", rejected = true) })
            TokenUsage(1, 2)
        }
        val inquiry = Inquiry(mapOf("test" to { client }), root.resolve("records"))
        inquiry.tools.register("count", "Increment the counter", "{}", Approval.Required) {
            increment(root)
            null
        }
        val saved = requireNotNull(inquiry.record(id))
        assertNull(saved.pendingApproval)
        val resumed = requireNotNull(inquiry.resume(id))
        try {
            val state = resumed.state.first { it.pendingApproval != null || it.result != null }
            assertNull(state.pendingApproval)
            assertTrue(state.result is TaskResult.Completed)
            assertTrue(saved.steps.single().exchanges.single().result.rejected)
            assertFalse(root.resolve("counter").exists())
        } finally {
            inquiry.cancel(id)
        }
    }

    @Test(timeout = 30_000)
    fun aSavedApprovalCanOnlyBeAnsweredWithTheNewRequestId() = runBlocking {
        val root = directory.root
        val (id) = killWriter(root, "approval")
        val handled = CompletableDeferred<Unit>()
        val client = ToolModelClient { request, _ ->
            check(request.history.single().result.error == null)
            TokenUsage(1, 2)
        }
        val inquiry = Inquiry(mapOf("test" to { client }), root.resolve("records"))
        inquiry.tools.register("count", "Increment the counter", "{}", Approval.Required) {
            handled.complete(Unit)
            null
        }
        val saved = requireNotNull(inquiry.get(id))
        val old = requireNotNull(saved.state.value.pendingApproval)
        assertEquals(AnswerResult.NoLongerPending, saved.respond(old.id, ApprovalDecision.Allow()))
        val resumed = requireNotNull(inquiry.resume(id))
        try {
            val state = resumed.state.first { it.pendingApproval != null || it.result != null }
            val fresh = requireNotNull(state.pendingApproval)
            assertNotEquals(old.id, fresh.id)
            assertEquals(old.toolCallId, fresh.toolCallId)
            assertEquals(AnswerResult.NoLongerPending, resumed.respond(old.id, ApprovalDecision.Allow()))
            assertFalse(handled.isCompleted)
            assertEquals(AnswerResult.Applied, resumed.respond(fresh.id, ApprovalDecision.Allow()))
            assertTrue(resumed.awaitResult() is TaskResult.Completed)
            assertTrue(handled.isCompleted)
            assertEquals(listOf(SpanStatus.Interrupted, SpanStatus.Succeeded),
                requireNotNull(inquiry.traces.get(id)).spans.filter { it.waitReason == WaitReason.Approval }.map { it.status })
        } finally {
            inquiry.cancel(id)
        }
    }

    @Test(timeout = 30_000)
    fun aSavedQuestionComesBackWithAFreshReplyId() = runBlocking {
        val root = directory.root
        val (id) = killWriter(root, "question")
        val client = ToolModelClient { request, emit ->
            check(request.history[1].result.error == "Tool disabled")
            emit(ModelOutput.Text(requireNotNull(request.history.first().userAnswer).text))
            TokenUsage(1, 2)
        }
        val inquiry = Inquiry(mapOf("test" to { client }), root.resolve("records"))
        inquiry.tools.register("count", "Increment the counter", "{}") {
            increment(root)
            null
        }
        val saved = requireNotNull(inquiry.get(id))
        val old = requireNotNull(saved.state.value.pendingQuestion)
        val resumed = requireNotNull(inquiry.resume(id))
        try {
            val fresh = requireNotNull(resumed.state.first { it.pendingQuestion != null || it.result != null }.pendingQuestion)
            assertNotEquals(old.id, fresh.id)
            assertEquals(old.prompt, fresh.prompt)
            assertEquals(AnswerResult.NoLongerPending, resumed.answer(old.id, "Stale"))
            assertEquals(AnswerResult.Applied, resumed.answer(fresh.id, "Tuesday"))
            assertEquals("Tuesday", (resumed.awaitResult() as TaskResult.Completed).text)
            assertFalse(root.resolve("counter").exists())
        } finally {
            inquiry.cancel(id)
        }
    }

    @Test(timeout = 30_000)
    fun anIncompatibleCheckpointLeavesTheSavedApprovalReadableAndCannotStartWork() = runBlocking {
        assertRecoveryUnavailable("checkpointVersion", JsonPrimitive(99))
    }

    @Test(timeout = 30_000)
    fun aMalformedCheckpointLeavesTheSavedApprovalReadableAndCannotStartWork() = runBlocking {
        assertRecoveryUnavailable("checkpoint", JsonPrimitive("unreadable checkpoint"))
    }

    private suspend fun assertRecoveryUnavailable(field: String, value: JsonElement) {
        val root = directory.root
        val (id) = killWriter(root, "approval")
        val file = root.resolve("records/$id.json")
        val savedData = Json.decodeFromString<JsonObject>(file.readText())
        val incompatible = JsonObject(savedData + (field to value)).toString()
        file.writeText(incompatible)
        var modelStarts = 0
        val inquiry = Inquiry(mapOf("test" to {
            modelStarts++
            ToolModelClient { _, _ -> TokenUsage(1, 2) }
        }), root.resolve("records"))
        inquiry.tools.register("count", "Increment the counter", "{}") {
            increment(root)
            null
        }
        val saved = requireNotNull(inquiry.record(id))
        val approval = requireNotNull(saved.pendingApproval)
        assertEquals(saved, inquiry.awaitingResume().single())
        assertEquals(incompatible, file.readText())

        val resumed = requireNotNull(inquiry.resume(id))
        val failed = TaskResult.Failed(TaskResult.Failed.Reason.RecoveryUnavailable)
        assertEquals(failed, resumed.awaitResult())
        assertEquals(saved.copy(result = failed, queueOrder = null), inquiry.record(id))
        val trace = requireNotNull(inquiry.traces.get(id))
        assertEquals(SpanStatus.Failed, trace.spans.first().status)
        assertEquals(SpanError.RecoveryUnavailable, trace.spans.first().error)
        assertTrue(trace.finishedAtEpochMillis != null)
        assertNull(resumed.state.value.pendingApproval)
        assertEquals(AnswerResult.NoLongerPending, resumed.respond(approval.id, ApprovalDecision.Allow()))
        assertEquals(0, modelStarts)
        assertFalse(root.resolve("counter").exists())
    }

    @Test(timeout = 30_000)
    fun resumeAfterDiscardWaitsOnlyForTheRemainingRetryIntervalAndKeepsUsage() = runBlocking {
        val (id, failedAt) = killWriter(directory.root, "retry")
        var retriedAt = 0L
        val inquiry = Inquiry(mapOf("test" to { ModelClient { _, emit ->
            retriedAt = System.currentTimeMillis()
            emit("Done")
            TokenUsage(2, 3)
        } }), directory.root.resolve("records"))
        assertEquals("", inquiry.get(id)?.state?.value?.text)
        // A fresh three-second delay here would exceed the original 4.5-second Task budget.
        delay(2_000)
        val resumed = requireNotNull(inquiry.resume(id))
        inquiry.awaitRestoredRetry(id)
        val result = resumed.awaitResult()
        assertEquals(TaskResult.Completed("Done", emptyList(), emptyList(), 2, TokenUsage(3, 3)), result)
        assertTrue("Retried at $retriedAt after failure at $failedAt", retriedAt >= failedAt.toLong() + 3_000)
        val spans = inquiry.traces.get(id)!!.spans
        assertEquals(listOf(SpanStatus.Interrupted, SpanStatus.Succeeded),
            spans.filter { it.waitReason == WaitReason.Retry }.map { it.status })
        val attempts = spans.filter { it.operation == SpanOperation.Model }
        assertEquals(listOf(TokenUsage(1, 0), TokenUsage(2, 3)), attempts.map { it.usage })
    }

    private suspend fun Inquiry.awaitRestoredRetry(id: String) {
        val waiting = traces.observe(id).first { trace ->
            trace.spans.any { it.waitReason == WaitReason.Retry && it.status == SpanStatus.Running } ||
                trace.finishedAtEpochMillis != null
        }
        assertEquals(listOf(SpanStatus.Interrupted, SpanStatus.Running),
            waiting.spans.filter { it.waitReason == WaitReason.Retry }.map { it.status })
    }

    @Test(timeout = 30_000)
    fun cancellingDuringRestoredRetryClosesOnlyTheNewWait() = runBlocking {
        val (id) = killWriter(directory.root, "retry")
        val inquiry = Inquiry(mapOf("test" to { ModelClient { _, _ -> error("Cancelled before retry") } }),
            directory.root.resolve("records"))
        val resumed = requireNotNull(inquiry.resume(id))
        inquiry.awaitRestoredRetry(id)
        assertTrue(inquiry.cancel(id))
        assertEquals(TaskResult.Cancelled, resumed.awaitResult())
        assertEquals(listOf(SpanStatus.Interrupted, SpanStatus.Cancelled),
            inquiry.traces.get(id)!!.spans.filter { it.waitReason == WaitReason.Retry }.map { it.status })
    }

    @Test(timeout = 30_000)
    fun resumeAfterDiscardCannotRetryADeclinedHint() =
        assertNoRetry("declined", TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure))

    @Test(timeout = 30_000)
    fun resumeAfterDiscardCannotOutliveTheTaskDeadline() = assertNoRetry("retry-timeout", TaskResult.LimitReached)

    private fun assertNoRetry(scenario: String, expected: TaskResult) = runBlocking {
        val (id) = killWriter(directory.root, scenario)
        var calls = 0
        val inquiry = Inquiry(mapOf("test" to { ModelClient { _, _ ->
            calls++
            TokenUsage(1, 1)
        } }), directory.root.resolve("records"))
        val result = requireNotNull(inquiry.resume(id)).awaitResult()
        assertEquals(expected, result)
        assertEquals(0, calls)
        val waits = inquiry.traces.get(id)!!.spans.filter { it.waitReason == WaitReason.Retry }
        if (expected == TaskResult.LimitReached) {
            assertEquals(listOf(SpanStatus.Interrupted, SpanStatus.LimitReached), waits.map { it.status })
        } else assertTrue(waits.isEmpty())
    }

    @Test(timeout = 30_000)
    fun anInterruptedModelCanRetryItsStepWithoutRunningABufferedCall() = runBlocking {
        val root = directory.root
        val (id) = killWriter(root, "model")
        val inquiry = Inquiry(mapOf("test" to { ModelClient { _, emit ->
            emit("Replacement.")
            TokenUsage(1, 2)
        } }), root.resolve("records"))
        assertEquals("Partial", inquiry.get(id)?.state?.value?.text)
        val resumed = requireNotNull(inquiry.resume(id))
        assertEquals("Replacement.", (resumed.awaitResult() as TaskResult.Completed).text)
        assertFalse(root.resolve("counter").exists())
        val attempts = requireNotNull(inquiry.traces.get(id)).spans.filter { it.operation == SpanOperation.Model }
        assertEquals(listOf(1, 1), attempts.map { it.stepId })
        assertEquals(listOf(1, 2), attempts.map { it.attempt })
        assertEquals(listOf(SpanStatus.Interrupted, SpanStatus.Succeeded), attempts.map { it.status })
    }

    @Test(timeout = 10_000)
    fun aLegacyRecordWithAnUnidentifiedCallStaysReadableAndDoesNotExecute() = runBlocking {
        val request = TaskRequest("Look for the saved effect", "test")
        val id = UUID.randomUUID().toString()
        val steps = listOf(TaskStep(1, "Checking", toolCallIds = listOf("old-call")))
        val legacy = TaskRecord(id, request, steps)
        directory.root.resolve("$id.json").writeText(Json.encodeToString(legacy))
        val inquiry = Inquiry(mapOf("test" to { error("An unknown legacy call must stop recovery") }), directory.root)
        assertEquals(legacy, inquiry.record(id))
        assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.RecoveryUnavailable),
            requireNotNull(inquiry.resume(id)).awaitResult())
        assertEquals(steps, inquiry.record(id)?.steps)
    }

    private fun killWriter(root: File, scenario: String): List<String> {
        val classpath = listOf(
            RecoveryWriter::class.java, Inquiry::class.java, Unit::class.java, kotlinx.coroutines.Job::class.java,
            kotlinx.serialization.KSerializer::class.java, kotlinx.serialization.json.Json::class.java,
            android.content.Context::class.java,
        ).map { File(requireNotNull(it.protectionDomain?.codeSource).location.toURI()).path }.distinct()
            .joinToString(File.pathSeparator)
        val java = File(System.getProperty("java.home"), "bin/java").path
        val writer = ProcessBuilder(java, "-cp", classpath, RecoveryWriter::class.java.name, root.path, scenario)
            .redirectErrorStream(true).start()
        try {
            val ready = writer.inputStream.bufferedReader().readLine()
            check(ready?.startsWith("ready ") == true) { "Writer did not reach its checkpoint: $ready" }
            return ready.removePrefix("ready ").split(" ")
        } finally {
            writer.destroyForcibly()
            check(writer.waitFor(5, TimeUnit.SECONDS))
        }
    }
}

object RecoveryWriter {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking<Unit> {
        val root = File(args[0])
        val scenario = args[1]
        if (scenario == "follow-up") {
            val client = ModelClient { instruction, _ ->
                if (instruction == "Hold the queue") awaitCancellation()
                TokenUsage(1, 2)
            }
            val inquiry = Inquiry(mapOf("test" to { client }), root.resolve("records"))
            val parent = inquiry.submit(TaskRequest("Start", "test", allowedApps = emptySet()))
            check(parent.awaitResult() is TaskResult.Completed)
            inquiry.submit(TaskRequest("Hold the queue", "test"))
            val child = (inquiry.followUp(parent.id, TaskRequest("Details", "test")) as FollowUpResult.Started).task
            check(inquiry.queue().single().id == child.id)
            println("ready ${child.id} ${parent.id}")
            awaitCancellation()
        }
        if (scenario == "network") {
            queueNetworkResume(root)
            return@runBlocking
        }
        if (scenario in setOf("retry", "declined", "retry-timeout")) {
            val start = CompletableDeferred<Unit>()
            var failedAt = 0L
            val client = ModelClient { _, emit ->
                start.await()
                emit("Discard me")
                failedAt = System.currentTimeMillis()
                throw PartialModelResponseException(
                    TokenUsage(1, 0), PartialModelResponseException.Reason.Incomplete,
                    if (scenario == "declined") 31_000L else 3_000L,
                )
            }
            val inquiry = Inquiry(mapOf("test" to { client }), root.resolve("records"))
            val limits = TaskLimits(totalTimeoutMillis = if (scenario == "retry-timeout") 1_500 else 4_500)
            val task = inquiry.submit(TaskRequest(scenario, "test", limits = limits))
            launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                task.events.first { it is TaskEvent.Snapshot && it.text.isEmpty() }
                println("ready ${task.id} $failedAt")
                kotlin.system.exitProcess(0)
            }
            start.complete(Unit)
            awaitCancellation()
        }
        val interrupted = CompletableDeferred<Unit>()
        val client = ToolModelClient { _, emit ->
            if (scenario == "deadline") delay(2_400)
            if (scenario == "question") {
                emit(ModelOutput.Call(ToolCall("question-1", "ask_user", """{"prompt":"Which day?"}""")))
            }
            emit(ModelOutput.Call(ToolCall("effect-1", "count", "{}")))
            if (scenario == "reject") emit(ModelOutput.Call(ToolCall("effect-2", "count", "{ }")))
            if (scenario == "model") {
                emit(ModelOutput.Text("Partial"))
                interrupted.complete(Unit)
                awaitCancellation()
            }
            TokenUsage(1, 2)
        }
        val inquiry = Inquiry(mapOf("test" to { client }), root.resolve("records"))
        val approval = if (scenario in setOf("approval", "reject", "deadline")) Approval.Required else Approval.None
        inquiry.tools.register("count", "Increment the counter", "{}", approval) {
            increment(root)
            interrupted.complete(Unit)
            awaitCancellation()
        }
        val disabled = if (scenario == "question") setOf("count") else emptySet()
        val limits = if (scenario == "deadline") TaskLimits(totalTimeoutMillis = 4_000) else TaskLimits()
        val task = inquiry.submit(TaskRequest(scenario, "test", disabledHostTools = disabled, limits = limits))
        when (scenario) {
            "reject" -> {
                val request = requireNotNull(task.state.first { it.pendingApproval != null }.pendingApproval)
                // Stop in the event callback, before respond can return or the model loop can advance.
                launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    task.events.first { it is TaskEvent.ApprovalResolved && it.decision == ApprovalDecision.Reject }
                    println("ready ${task.id}")
                    kotlin.system.exitProcess(0)
                }
                task.respond(request.id, ApprovalDecision.Reject)
                awaitCancellation()
            }
            "approval", "deadline" -> {
                val state = task.state.first { it.pendingApproval != null || it.result != null }
                check(state.pendingApproval != null)
            }
            "question" -> task.state.first { it.pendingQuestion != null }
            else -> interrupted.await()
        }
        val queued = if (scenario == "effect") {
            val next = inquiry.submit(TaskRequest("parked", "test"))
            check(inquiry.queue().single().id == next.id)
            " ${next.id}"
        } else ""
        println("ready ${task.id}$queued")
        awaitCancellation()
    }

    private suspend fun queueNetworkResume(root: File): Nothing {
        val online = MutableStateFlow(true)
        val active = CompletableDeferred<Unit>()
        val remote = object : ToolModelClient, NetworkModelClient {
            override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
                check(request.history.isEmpty())
                emit(ModelOutput.Call(ToolCall("file", "save_file", "{}")))
                return TokenUsage(2, 3)
            }
        }
        val local = ToolModelClient { _, _ ->
            active.complete(Unit)
            awaitCancellation()
        }
        val inquiry = Inquiry(mapOf("test" to { remote }, "local" to { local }), root.resolve("records"), online)
        inquiry.tools.register("save_file", "Save the file", "{}") {
            increment(root)
            inquiry.tools.files().create("draft.txt", "text/plain") { it.write(42) }
            online.value = false
            null
        }
        val task = inquiry.submit(TaskRequest("Save the file", "test",
            limits = TaskLimits(totalTimeoutMillis = 20_000, networkWaitTimeoutMillis = 150)))
        task.state.first { it.pauseReason == TaskPauseReason.NetworkTimeout }
        val checkpoint = requireNotNull(inquiry.record(task.id)?.networkCheckpoint)
        check(checkpoint.remainingRunMillis in 1 until 20_000L)
        val activeTask = inquiry.submit(TaskRequest("Hold the queue", "local"))
        active.await()
        online.value = true
        check(inquiry.resume(task.id) === task)
        check(inquiry.queue().single().id == task.id)
        println("ready ${task.id} ${checkpoint.fileIds.single()} ${checkpoint.remainingRunMillis} ${activeTask.id}")
        awaitCancellation()
    }
}

private fun increment(root: File) {
    val counter = root.resolve("counter")
    val next = if (counter.exists()) counter.readText().toInt() + 1 else 1
    FileOutputStream(counter).use {
        it.write(next.toString().toByteArray())
        it.fd.sync()
    }
}
