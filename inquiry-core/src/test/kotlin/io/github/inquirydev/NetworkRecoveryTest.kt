package io.github.inquirydev

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NetworkRecoveryTest {
    @get:Rule val directory = TemporaryFolder()

    @Test(timeout = 10_000)
    fun timeParkedAfterNetworkExpiryDoesNotSpendTheRemainingRunBudget() = runBlocking {
        val online = MutableStateFlow(false)
        val client = NetworkModelClient { _, emit ->
            emit("Online")
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("remote" to { client }), directory.root, online)
        val limits = TaskLimits(totalTimeoutMillis = 2_000, networkWaitTimeoutMillis = 100)
        val task = inquiry.submit(TaskRequest("Review", "remote", limits = limits))
        val state = task.state.first { it.pauseReason != null || it.result != null }
        assertEquals(TaskPauseReason.NetworkTimeout, state.pauseReason)
        val remaining = requireNotNull(inquiry.record(task.id)?.networkCheckpoint?.remainingRunMillis)
        assertTrue(remaining in 1 until 2_000L)
        delay(2_100)
        online.value = true
        assertSame(task, inquiry.resume(task.id))
        assertEquals("Online", (task.awaitResult() as TaskResult.Completed).text)
    }

    @Test(timeout = 10_000)
    fun aMissingModelClosesTheTraceOfAParkedTaskInTheSameProcess() = runBlocking {
        val owner = Inquiry(
            mapOf("remote" to { NetworkModelClient { _, _ -> error("Offline") } }),
            directory.root, MutableStateFlow(false),
        )
        val task = owner.submit(TaskRequest("Review", "remote", limits = TaskLimits(networkWaitTimeoutMillis = 100)))
        task.state.first { it.pauseReason == TaskPauseReason.NetworkTimeout }
        val other = Inquiry(mapOf("other" to { error("Must not switch models") }), directory.root)
        assertSame(task, other.resume(task.id))
        assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientMissing), task.awaitResult())
        val trace = requireNotNull(owner.traces.get(task.id))
        assertEquals(SpanStatus.Failed, trace.spans.first().status)
        assertEquals(SpanError.ModelClientMissing, trace.spans.first().error)
        assertNotNull(trace.finishedAtEpochMillis)
    }

    @Test(timeout = 10_000)
    fun waitsBeforeCallingTheModelAndResumesOnceWhenTheConnectionReturns() = runBlocking {
        val online = MutableStateFlow(false)
        val calls = AtomicInteger()
        val inquiry = Inquiry(
            mapOf("remote" to {
                NetworkModelClient { _, emit ->
                    calls.incrementAndGet()
                    emit("Done")
                    TokenUsage(1, 1)
                }
            }),
            connectivity = online,
        )
        val task = inquiry.submit(TaskRequest("Review", "remote"))
        val wait = async(start = CoroutineStart.UNDISPATCHED) {
            task.observe().first {
                it is TaskEvent.NetworkWaiting || it is TaskEvent.Snapshot && it.pendingNetworkWait != null
            }
        }
        try {
            assertEquals(0, wait.await().stepId)
            assertNotNull(task.state.value.pendingNetworkWait)
            assertEquals(600_000L, task.state.value.pendingNetworkWait?.timeoutMillis)
            assertNotNull(inquiry.record(task.id)?.pendingNetworkWait)
            assertEquals(0, calls.get())
            online.value = true
            assertTrue(task.awaitResult() is TaskResult.Completed)
            assertEquals(1, calls.get())
            assertNull(task.state.value.pendingNetworkWait)
        } finally {
            if (task.state.value.result == null) {
                inquiry.cancel(task.id)
                task.awaitResult()
            }
        }
    }

    @Test(timeout = 10_000)
    fun expiryMakesRoomAndExplicitResumeGoesAheadOfWaitingWorkWithoutRepeatingTools() = runBlocking {
        val online = MutableStateFlow(true)
        val ran = CopyOnWriteArrayList<String>()
        val effects = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val active = CompletableDeferred<Unit>()
        val remote = networkToolClient { request, emit ->
            ran += request.instruction
            if (request.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("effect", "save", "{}")))
            } else {
                assertEquals("effect", request.history.single().call.id)
                emit(ModelOutput.Text("Done"))
            }
            TokenUsage(2, 3)
        }
        val local = ToolModelClient { request, _ ->
            ran += request.instruction
            if (request.instruction == "active") {
                active.complete(Unit)
                release.await()
            }
            TokenUsage(0, 0)
        }
        val inquiry = Inquiry(mapOf("remote" to { remote }, "local" to { local }), connectivity = online)
        inquiry.tools.register("save", "Save an effect", "{}") {
            effects.incrementAndGet()
            online.value = false
            null
        }
        val task = inquiry.submit(TaskRequest("remote", "remote", limits = TaskLimits(networkWaitTimeoutMillis = 250)))
        task.state.first { it.pendingNetworkWait != null }
        val next = inquiry.submit(TaskRequest("active", "local"))
        val later = inquiry.submit(TaskRequest("later", "local"))
        task.state.first { it.pauseReason == TaskPauseReason.NetworkTimeout }
        active.await()
        assertEquals(1, effects.get())
        assertEquals(listOf(later.id), inquiry.queue().map { it.id })
        val saved = inquiry.record(task.id)!!
        assertEquals(TaskPauseReason.NetworkTimeout, saved.pauseReason)
        assertNull(saved.result)
        assertNull(saved.pendingNetworkWait)
        val trace = inquiry.traces.get(task.id)!!
        assertEquals(SpanStatus.Interrupted, trace.spans.single { it.waitReason == WaitReason.Network }.status)
        assertNull(trace.finishedAtEpochMillis)
        online.value = true
        assertSame(task, inquiry.get(task.id))
        assertNull(withTimeoutOrNull(25) { task.awaitResult() })
        assertEquals(listOf("remote", "active"), ran.toList())
        assertSame(task, inquiry.resume(task.id))
        assertSame(task, inquiry.resume(task.id))
        assertEquals(listOf(task.id, later.id), inquiry.queue().map { it.id })
        assertFalse(next.state.value.isQueued)
        release.complete(Unit)
        assertEquals(TaskResult.Completed("Done", emptyList(), emptyList(), 2, TokenUsage(4, 6)), task.awaitResult())
        later.awaitResult()
        assertEquals(listOf("remote", "active", "remote", "later"), ran.toList())
        assertEquals(1, effects.get())
        assertEquals(1, inquiry.traces.get(task.id)!!.spans.count { it.waitReason == WaitReason.Network })
    }

    @Test(timeout = 10_000)
    fun aConnectionAfterCancellationOrTotalDeadlineCannotStartTheModel() = runBlocking {
        val online = MutableStateFlow(false)
        val calls = AtomicInteger()
        val inquiry = Inquiry(
            mapOf("remote" to { NetworkModelClient { _, _ -> calls.incrementAndGet(); TokenUsage(0, 0) } }),
            connectivity = online,
        )
        val cancelled = inquiry.submit(TaskRequest("Cancel", "remote"))
        cancelled.state.first { it.pendingNetworkWait != null }
        assertTrue(inquiry.cancel(cancelled.id))
        assertEquals(TaskResult.Cancelled, cancelled.awaitResult())
        val expired = inquiry.submit(TaskRequest("Limit", "remote", limits = TaskLimits(totalTimeoutMillis = 300)))
        expired.state.first { it.pendingNetworkWait != null }
        assertEquals(TaskResult.LimitReached, expired.awaitResult())
        online.value = true
        assertEquals(0, calls.get())
        for (task in listOf(cancelled, expired)) {
            assertNull(inquiry.record(task.id)?.pendingNetworkWait)
            assertNull(inquiry.resume(task.id))
        }
    }

    @Test(timeout = 10_000)
    fun aLegacyNetworkCheckpointCanBeOpenedPassivelyAndResumedFromItsRecordedScope() = runBlocking {
        val original = directory.newFolder("original")
        val reopened = directory.newFolder("reopened")
        val online = MutableStateFlow(false)
        val calls = AtomicInteger()
        val registration = mapOf("remote" to {
            networkToolClient { request, emit ->
                calls.incrementAndGet()
                assertEquals("Original task", request.instruction)
                assertTrue(request.tools.none { it.name == "disabled" })
                emit(ModelOutput.Text("Restored"))
                TokenUsage(1, 1)
            }
        })
        val before = Inquiry(registration, original, online)
        val request = TaskRequest(
            "Original task", "remote", disabledHostTools = setOf("disabled"),
            limits = TaskLimits(networkWaitTimeoutMillis = 100),
        )
        val task = before.submit(request)
        task.state.first { it.pauseReason != null }
        assertTrue(original.copyRecursively(reopened, overwrite = true))
        // Older stores wrote only the TaskRecord and its networkCheckpoint.
        reopened.resolve("${task.id}.json").writeText(Json.encodeToString(requireNotNull(before.record(task.id))))
        online.value = true

        val after = Inquiry(registration, reopened, online)
        after.tools.register("disabled", "Disabled for the saved Task", "{}") { error("Must stay disabled") }
        val snapshot = after.get(task.id)?.observe()?.first() as TaskEvent.Snapshot
        assertEquals(TaskPauseReason.NetworkTimeout, snapshot.pauseReason)
        assertEquals(request, after.unfinished().single().request)
        assertEquals(0, calls.get())
        val result = after.resume(task.id)!!.awaitResult() as TaskResult.Completed
        assertEquals("Restored", result.text)
        assertEquals(1, calls.get())
        assertEquals(1, after.traces.get(task.id)!!.spans.count { it.waitReason == WaitReason.Network })
    }

    @Test(timeout = 10_000)
    fun losingConnectivityDuringRetryAfterParksWithoutReplayingOrDroppingUsage() = runBlocking {
        val online = MutableStateFlow(true)
        val attempts = AtomicInteger()
        val client = NetworkModelClient { _, emit ->
            if (attempts.incrementAndGet() == 1) {
                throw PartialModelResponseException(TokenUsage(1, 0), PartialModelResponseException.Reason.Incomplete, 1_000)
            }
            emit("Done")
            TokenUsage(2, 3)
        }
        val inquiry = Inquiry(mapOf("remote" to { client }), directory.root, online)
        val task = inquiry.submit(TaskRequest("Review", "remote", limits = TaskLimits(networkWaitTimeoutMillis = 100)))
        inquiry.traces.observe(task.id).first { it.spans.last().waitReason == WaitReason.Retry }
        online.value = false
        val parked = task.state.first { it.pauseReason != null || it.result != null }
        assertEquals(TaskPauseReason.NetworkTimeout, parked.pauseReason)
        assertEquals(1, attempts.get())
        val saved = requireNotNull(inquiry.record(task.id)?.networkCheckpoint)
        assertEquals(TokenUsage(1, 0), saved.usage)
        assertEquals(1, saved.partialRetries)
        online.value = true
        assertSame(task, inquiry.resume(task.id))
        assertEquals(TaskResult.Completed("Done", emptyList(), emptyList(), 2, TokenUsage(3, 3)), task.awaitResult())
        assertEquals(2, attempts.get())
        val spans = inquiry.traces.get(task.id)!!.spans
        assertEquals(SpanStatus.Succeeded, spans.single { it.waitReason == WaitReason.Retry }.status)
    }

    @Test(timeout = 10_000)
    fun disconnectionPartialResponseAndFatalFailureHaveDistinctTracesAndNoIncompleteToolEffects() = runBlocking {
        val online = MutableStateFlow(true)
        val started = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val effects = AtomicInteger()
        val inquiry = Inquiry(mapOf("remote" to {
            networkToolClient { _, emit ->
                emit(ModelOutput.Text("Incomplete"))
                emit(ModelOutput.Call(ToolCall("discarded", "save", "{}")))
                when (attempts.incrementAndGet()) {
                    1 -> {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                    2 -> throw PartialModelResponseException()
                    else -> error("Nonretryable")
                }
            }
        }), connectivity = online)
        inquiry.tools.register("save", "Save an effect", "{}") {
            effects.incrementAndGet()
            null
        }
        val task = inquiry.submit(TaskRequest("Try", "remote"))
        started.await()
        val wait = async(start = CoroutineStart.UNDISPATCHED) { task.events.first { it is TaskEvent.NetworkWaiting } }
        online.value = false
        assertEquals(1, wait.await().stepId)
        assertEquals("", task.state.value.text)
        val restored = async(start = CoroutineStart.UNDISPATCHED) { task.events.first { it is TaskEvent.NetworkRestored } }
        online.value = true
        assertEquals(1, restored.await().stepId)
        assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure), task.awaitResult())
        val spans = inquiry.traces.get(task.id)!!.spans
        assertEquals(listOf(WaitReason.Network, WaitReason.Retry), spans.mapNotNull { it.waitReason })
        assertEquals(
            listOf(SpanStatus.Interrupted, SpanStatus.Failed, SpanStatus.Failed),
            spans.filter { it.operation == SpanOperation.Model }.map { it.status },
        )
        assertEquals(1, spans.count { it.operation == SpanOperation.Model && it.error == SpanError.PartialResponse })
        assertEquals(0, effects.get())
    }
}

private fun networkToolClient(
    run: suspend (ModelRequest, suspend (ModelOutput) -> Unit) -> TokenUsage,
): ToolModelClient = object : NetworkModelClient, ToolModelClient {
    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage =
        run(request, emit)
}
