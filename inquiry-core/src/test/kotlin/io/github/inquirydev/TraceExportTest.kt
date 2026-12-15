package io.github.inquirydev

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TraceExportTest {
    @Test fun defaultExportContainsOnlyVersionedStructuredDiagnostics() = runBlocking {
        val inquiry = Inquiry(mapOf("local" to { ModelClient { _, emit ->
            emit("CREDENTIAL_CANARY")
            throw IllegalStateException("EXCEPTION_CANARY")
        } }))
        val task = inquiry.submit(TaskRequest("RAW_OCR_CANARY SENSITIVE_SCREEN_CANARY", "local"))
        assertTrue(task.awaitResult() is TaskResult.Failed)
        val output = ByteArrayOutputStream()
        assertTrue(inquiry.traces.export(task.id, output))
        val raw = output.toString(Charsets.UTF_8.name())
        val document = Json.parseToJsonElement(raw).jsonObject
        assertEquals("1.0", document["schemaVersion"]?.jsonPrimitive?.content)
        assertEquals("standard", document["level"]?.jsonPrimitive?.content)
        assertEquals(task.id, document["taskId"]?.jsonPrimitive?.content)
        assertTrue(document.getValue("spans").jsonArray.any {
            it.jsonObject["error"]?.jsonPrimitive?.content == "ModelClientFailure"
        })
        listOf("CREDENTIAL", "RAW_OCR", "SENSITIVE_SCREEN", "EXCEPTION").forEach {
            assertFalse(raw.contains("${it}_CANARY"))
        }
    }

    @Test fun detailedExportIsRejectedWithoutExplicitDebugConfiguration() = runBlocking {
        val inquiry = Inquiry(mapOf("local" to { ModelClient { _, _ -> TokenUsage(1, 1) } }))
        val task = inquiry.submit(TaskRequest("Fixture", "local"))
        assertTrue(task.awaitResult() is TaskResult.Completed)
        for (level in listOf(TraceLevel.Verbose, TraceLevel.Full)) {
            val failure = runCatching {
                inquiry.traces.export(task.id, ByteArrayOutputStream(), level)
            }.exceptionOrNull()
            // A release (non-debug) core build rejects detailed export outright; a debug
            // build still requires explicit detail configuration before submission.
            assertTrue("$level: $failure", failure is IllegalStateException)
        }
    }

    @Test fun failedExportMarksOnlyDiagnosticsIncomplete() = runBlocking {
        val inquiry = Inquiry(mapOf("local" to { ModelClient { _, _ -> TokenUsage(1, 1) } }))
        val task = inquiry.submit(TaskRequest("Fixture", "local"))
        assertTrue(task.awaitResult() is TaskResult.Completed)
        val sink = object : OutputStream() {
            override fun write(byte: Int) = throw IOException("Fixture destination unavailable")
        }
        assertTrue(runCatching { inquiry.traces.export(task.id, sink) }.exceptionOrNull() is IOException)
        assertTrue(requireNotNull(inquiry.traces.get(task.id)).incomplete)
        assertTrue(inquiry.record(task.id)?.result is TaskResult.Completed)
    }
}
