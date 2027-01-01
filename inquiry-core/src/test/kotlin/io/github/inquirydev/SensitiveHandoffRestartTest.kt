package io.github.inquirydev

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SensitiveHandoffRestartTest {
    @get:Rule val directory = TemporaryFolder()

    @Test(timeout = 60_000)
    fun deathLeavesSensitiveHandoffParkedRedactedAndResumableOnlyById() = runBlocking {
        val root = directory.root
        val records = root.resolve("records")
        val modelCalls = AtomicInteger()
        val first = sensitiveInquiry(records, modelCalls)
        val task = first.submit(
            sensitiveRequest(limits = TaskLimits(totalTimeoutMillis = 60_000)),
        )
        task.state.first { it.pendingHostUi?.kind == HostUiKind.SensitiveScreen }

        // Persisted storage at the kill: category and target retained, parameters gone.
        val savedText = records.resolve("${task.id}.json").readText()
        assertTrue("category retained: $savedText", savedText.contains("verification_code"))
        assertTrue("target retained: $savedText", savedText.contains("dev.inquiry.logistics"))
        assertFalse("pending parameters must not persist: $savedText", savedText.contains("hunter2-secret"))
        assertFalse("pending parameters must not persist: $savedText", savedText.contains("Enter the secret text"))
        assertEquals(1, modelCalls.get())

        // Simulated process death: only a copy of the saved records survives.
        val restarted = root.resolve("restarted")
        records.copyRecursively(restarted, overwrite = true)
        assertTrue(first.cancel(task.id))
        assertEquals(TaskResult.Cancelled, task.awaitResult())

        val resumedModelCalls = AtomicInteger()
        val second = sensitiveInquiry(restarted, resumedModelCalls)

        // Reconnect by Task ID only: no automatic observation, polling or resumption.
        val saved = requireNotNull(second.get(task.id))
        assertTrue(saved.state.value.isInterrupted)
        assertNull(saved.state.value.result)
        val parked = requireNotNull(saved.state.value.pendingHostUi)
        assertEquals(HostUiKind.SensitiveScreen, parked.kind)
        assertEquals("verification_code", parked.category)
        assertEquals("dev.inquiry.logistics", parked.targetPackage)
        assertEquals(0, resumedModelCalls.get())

        // Explicit resume re-enters the handoff wait; the model is not called while
        // the User has not personally continued, and cancellation still applies.
        val resumed = requireNotNull(second.resume(task.id))
        val waiting = resumed.state.first {
            it.result != null || it.pendingHostUi?.kind == HostUiKind.SensitiveScreen
        }
        assertNull(waiting.result)
        assertNotEquals(parked.id, waiting.pendingHostUi?.id)
        assertEquals("verification_code", waiting.pendingHostUi?.category)
        assertEquals("dev.inquiry.logistics", waiting.pendingHostUi?.targetPackage)
        assertEquals(0, resumedModelCalls.get())
        assertTrue(second.cancel(task.id))
        assertEquals(TaskResult.Cancelled, resumed.awaitResult())
        assertEquals(0, resumedModelCalls.get())
    }

    @Test(timeout = 60_000)
    fun resumedSensitiveWaitHonoursTotalDeadline() = runBlocking {
        val root = directory.root
        val records = root.resolve("records")
        val first = sensitiveInquiry(records, AtomicInteger(), beforeCallMillis = 1_500)
        val task = first.submit(
            sensitiveRequest(limits = TaskLimits(totalTimeoutMillis = 3_000)),
        )
        task.state.first {
            it.pendingHostUi?.kind == HostUiKind.SensitiveScreen || it.result != null
        }
        assertEquals(HostUiKind.SensitiveScreen, task.state.value.pendingHostUi?.kind)
        val saved = records.resolve("${task.id}.json").readText()
        val restarted = root.resolve("restarted")
        records.copyRecursively(restarted, overwrite = true)
        assertTrue(first.cancel(task.id))
        task.awaitResult()

        val resumedModelCalls = AtomicInteger()
        val second = sensitiveInquiry(restarted, resumedModelCalls)
        val resumed = requireNotNull(second.resume(task.id))
        assertEquals(TaskResult.LimitReached, withTimeoutOrNull(2_500) { resumed.awaitResult() })
        assertEquals(0, resumedModelCalls.get())
        val checkpoint = Json.parseToJsonElement(saved).jsonObject.getValue("checkpoint").jsonObject
        assertTrue(checkpoint.getValue("remainingRunMillis").jsonPrimitive.long in 1..1_500)
        assertTrue(checkpoint.getValue("runDeadlineEpochMillis").jsonPrimitive.long <= System.currentTimeMillis())
        assertFalse(saved.contains("hunter2-secret"))
    }

    private fun sensitiveRequest(limits: TaskLimits) = TaskRequest(
        "sensitive", "test", limits = limits, integrations = setOf("operate_fixture"),
        allowedApps = setOf("dev.inquiry.logistics"), targetApps = mapOf("operate_fixture" to "dev.inquiry.logistics"),
    )

    private fun sensitiveInquiry(records: File, modelCalls: AtomicInteger, beforeCallMillis: Long = 0): Inquiry {
        val inquiry = Inquiry(mapOf("test" to {
            ToolModelClient { _, emit ->
                modelCalls.incrementAndGet()
                delay(beforeCallMillis)
                emit(ModelOutput.Call(ToolCall("act-1", "operate_fixture",
                    """{"action":"type","consequential":false,"text":"hunter2-secret","explanation":"Enter the secret text"}""")))
                TokenUsage(1, 2)
            }
        }), records)
        // The Android-free seam of the handoff: persist the minimal pending state,
        // then wait as the sensitive prompt does (no Host screen exists in core tests).
        inquiry.tools.registerScreenOperation(
            "operate_fixture", "Sensitive fixture", "{}", available = { true },
            scope = TargetScreenScope("dev.inquiry.logistics", overlay = true),
        ) {
            val call = checkNotNull(coroutineContext[HostUiCall])
            val pending = call.sensitiveResume
                ?: SensitiveHandoffPending(call.callId, "verification_code", "dev.inquiry.logistics")
            call.waitForUser(HostUiKind.SensitiveScreen, pending.category, pending.targetPackage, pending) {
                awaitCancellation()
            }
            buildJsonObject { put("status", "unexpected") }
        }
        return inquiry
    }
}
