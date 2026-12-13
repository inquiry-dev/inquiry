package io.github.inquirydev

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class TraceDetailExportTest {
    private val app = RuntimeEnvironment.getApplication()
    private val records = app.noBackupFilesDir.resolve(UUID.randomUUID().toString())
    private val review = TraceDetailReview { _, candidate ->
        if (candidate is JsonObject) candidate["public"] else candidate.takeIf {
            it == JsonPrimitive("fixture instruction") || it == JsonPrimitive("fixture response")
        }
    }

    @Test fun explicitVerboseExportUsesLiveReviewedValuesAndKeepsStandardAsDefault() = runBlocking {
        val inquiry = example()
        val disabled = inquiry.submit(TaskRequest("fixture instruction", "local"))
        disabled.awaitResult()
        assertRejected { inquiry.traces.export(disabled.id, ByteArrayOutputStream(), TraceLevel.Verbose) }
        enable(inquiry, TraceLevel.Verbose)
        assertFalse(export(inquiry, disabled.id, TraceLevel.Verbose).contains("fixture instruction"))

        val task = inquiry.submit(TaskRequest("fixture instruction", "local"))
        assertTrue(task.awaitResult() is TaskResult.Completed)
        val standard = export(inquiry, task.id)
        val verbose = export(inquiry, task.id, TraceLevel.Verbose)
        assertFalse(standard.contains("fixture instruction"))
        listOf("modelInput", "modelOutput", "toolArguments", "toolResult",
            "fixture instruction", "fixture response", "permitted argument", "permitted result").forEach {
            assertTrue("Missing $it", verbose.contains(it))
        }
        assertCanariesAbsent(standard, verbose)
        assertRejected { inquiry.traces.export(task.id, ByteArrayOutputStream(), TraceLevel.Full) }
        assertNotNull(inquiry.record(task.id))
    }

    @Test fun fullZipIncludesOnlyCheckedPngsAndReviewedOrdinaryTree() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val inquiry = Inquiry(mapOf("local" to { ModelClient { _, _ ->
            entered.complete(Unit)
            release.await()
            TokenUsage(1, 1)
        } }), records)
        enable(inquiry, TraceLevel.Full)
        val task = inquiry.submit(TaskRequest("CREDENTIAL_CANARY", "local"))
        entered.await()
        try {
            val span = requireNotNull(inquiry.traces.get(task.id)).spans.single { it.operation == SpanOperation.Model }
            val image = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            val blocked = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            val safe = JsonObject(mapOf("public" to JsonPrimitive("ordinary tree")))
            val sensitive = JsonObject(mapOf("public" to JsonPrimitive("SENSITIVE_SCREEN_CANARY")))
            val ocr = JsonObject(mapOf("public" to JsonPrimitive("RAW_OCR_CANARY")))
            val passed = ScreenDiagnosticCheck.Passed
            inquiry.traces.recordScreen(task.id, span.id, sensitive, blocked, ScreenDiagnosticCheck.Sensitive, passed)
            inquiry.traces.recordScreen(task.id, span.id, ocr, blocked, ScreenDiagnosticCheck.Incomplete, passed)
            inquiry.traces.recordScreen(task.id, span.id, null, blocked, passed, ScreenDiagnosticCheck.Incomplete)
            inquiry.traces.recordScreen(task.id, span.id, sensitive, blocked, passed, ScreenDiagnosticCheck.Sensitive)
            inquiry.traces.recordScreen(task.id, span.id, safe, image, passed, passed)
        } finally {
            release.complete(Unit)
        }
        task.awaitResult()
        val verbose = export(inquiry, task.id, TraceLevel.Verbose)
        assertTrue(verbose.contains("ordinary tree"))
        assertFalse(verbose.contains("screenshots"))
        val output = ByteArrayOutputStream()
        assertTrue(inquiry.traces.export(task.id, output, TraceLevel.Full))
        val entries = unzip(output.toByteArray())
        assertEquals(setOf("trace.json", "screenshots/1.png"), entries.keys)
        val json = entries.getValue("trace.json").decodeToString()
        assertTrue(json.contains("ordinary tree"))
        assertTrue(json.contains("screenshots/1.png"))
        assertCanariesAbsent(json, verbose, export(inquiry, task.id))
        val saved = entries.getValue("screenshots/1.png")
        assertEquals(listOf(137, 80, 78, 71), saved.take(4).map { it.toInt() and 255 })
        assertEquals(10, saved[19].toInt()) // PNG IHDR width, big endian
    }

    @Test(timeout = 30_000)
    fun resumedExportsKeepReviewedDetailsLinkedToTheInterruptedTool() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val original = Inquiry(mapOf("local" to {
            ToolModelClient { _, emit ->
                emit(ModelOutput.Call(ToolCall("CREDENTIAL_CANARY", "lookup",
                    """{"public":"permitted argument","private":"CREDENTIAL_CANARY"}""")))
                TokenUsage(1, 1)
            }
        }), records)
        enable(original, TraceLevel.Full)
        original.tools.register("lookup", "Lookup", "{}") {
            entered.complete(Unit)
            awaitCancellation()
        }
        val task = original.submit(TaskRequest("fixture instruction", "local"))
        val copied = app.noBackupFilesDir.resolve(UUID.randomUUID().toString())
        try {
            entered.await()
            assertTrue(records.copyRecursively(copied))
        } finally {
            original.cancel(task.id)
            task.awaitResult()
        }

        val reopened = Inquiry(mapOf("local" to {
            ToolModelClient { request, emit ->
                assertTrue(request.history.single().result.interrupted)
                emit(ModelOutput.Text("fixture response"))
                TokenUsage(1, 1)
            }
        }), copied)
        enable(reopened, TraceLevel.Full)
        var repeated = false
        reopened.tools.register("lookup", "Lookup", "{}") {
            repeated = true
            null
        }
        val interrupted = requireNotNull(reopened.traces.get(task.id)).spans.single { it.operation == SpanOperation.Tool }
        assertEquals(SpanStatus.Interrupted, interrupted.status)
        assertTrue(requireNotNull(reopened.resume(task.id)).awaitResult() is TaskResult.Completed)
        assertFalse(repeated)

        val standard = export(reopened, task.id)
        val verbose = export(reopened, task.id, TraceLevel.Verbose)
        val output = ByteArrayOutputStream()
        assertTrue(reopened.traces.export(task.id, output, TraceLevel.Full))
        val full = unzip(output.toByteArray()).getValue("trace.json").decodeToString()
        assertCanariesAbsent(standard, verbose, full)
        assertFalse(Json.parseToJsonElement(standard).jsonObject.containsKey("details"))
        for (document in listOf(verbose, full)) {
            val detail = Json.parseToJsonElement(document).jsonObject.getValue("details").jsonArray
                .map { it.jsonObject }.single { it["kind"] == JsonPrimitive("toolArguments") }
            assertEquals(JsonPrimitive(interrupted.id), detail["spanId"])
            assertEquals(JsonPrimitive("permitted argument"), detail["value"])
            assertTrue(document.contains("fixture response"))
        }
        assertTrue(reopened.delete(task.id))
        for (level in TraceLevel.entries) {
            assertFalse(reopened.traces.export(task.id, ByteArrayOutputStream(), level))
        }
    }

    @Test fun storageRotatesBySizeAndAgeWithoutDeletingTaskOrStandardTrace() = runBlocking {
        val inquiry = example()
        enable(inquiry, TraceLevel.Verbose, TraceDetailRetention(maxBytes = 340))
        val first = inquiry.submit(TaskRequest("fixture instruction", "local"))
        first.awaitResult()
        val second = inquiry.submit(TaskRequest("fixture instruction", "local"))
        second.awaitResult()
        assertFalse(export(inquiry, first.id, TraceLevel.Verbose).contains("fixture response"))
        assertTrue(export(inquiry, second.id, TraceLevel.Verbose).contains("fixture response"))
        assertTrue(detailFiles().sumOf(File::length) <= 340L)

        // Change a recognized record by adding an optional field from a later minor revision.
        val retained = detailFiles().first()
        retained.writeText(retained.readText().trimEnd('}') + ""","optionalFutureField":"future"}""")
        enable(inquiry, TraceLevel.Verbose)
        assertTrue(export(inquiry, second.id, TraceLevel.Verbose).contains("fixture response"))
        enable(inquiry, TraceLevel.Verbose, TraceDetailRetention(maxAgeMillis = 1))
        assertFalse(export(inquiry, second.id, TraceLevel.Verbose).contains("fixture response"))
        assertNotNull(inquiry.record(first.id))
        assertNotNull(inquiry.traces.get(first.id))
        assertNotNull(inquiry.record(second.id))
        assertNotNull(inquiry.traces.get(second.id))
        enable(inquiry, TraceLevel.Verbose)
        val third = inquiry.submit(TaskRequest("fixture instruction", "local"))
        third.awaitResult()
        assertTrue(detailFiles().isNotEmpty())
        assertTrue(inquiry.traces.delete(third.id))
        assertTrue(detailFiles().none { it.name.startsWith(third.id) })
        assertNotNull(inquiry.record(third.id))
        assertTrue(inquiry.delete(second.id))
    }

    @Test fun reviewerFailureWithholdsCandidateAndLeavesTaskOperational() = runBlocking {
        val inquiry = example()
        app.applicationInfo.flags = app.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        inquiry.traces.configureDetails(app, TraceLevel.Verbose, TraceDetailReview { _, _ -> error("review failed") })
        val task = inquiry.submit(TaskRequest("CREDENTIAL_CANARY", "local"))
        assertTrue(task.awaitResult() is TaskResult.Completed)
        val export = export(inquiry, task.id, TraceLevel.Verbose)
        assertCanariesAbsent(export)
        assertTrue(requireNotNull(inquiry.traces.get(task.id)).incomplete)
        assertEquals(JsonPrimitive(true), Json.parseToJsonElement(export).jsonObject["incomplete"])
    }

    @Test fun debugLibraryRejectsNonDebuggableHost() = runBlocking {
        app.applicationInfo.flags = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        val inquiry = example()
        assertRejected { inquiry.traces.configureDetails(app, TraceLevel.Verbose, review) }
    }

    private fun example(): Inquiry {
        val client = ToolModelClient { request, emit ->
            if (request.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("id-CREDENTIAL_CANARY", "lookup",
                    """{"public":"permitted argument","credential":"CREDENTIAL_CANARY"}""")))
                emit(ModelOutput.Call(ToolCall("screen", "read_screen", """{"raw":"RAW_OCR_CANARY"}""")))
            }
            emit(ModelOutput.Text("fixture response"))
            TokenUsage(1, 2)
        }
        return Inquiry(mapOf("local" to { client }), records).apply {
            tools.register("lookup", "Lookup", "{}") {
                JsonObject(mapOf("public" to JsonPrimitive("permitted result"), "private" to JsonPrimitive("CREDENTIAL_CANARY")))
            }
            tools.registerScreen("read_screen", "Screen", "{}") {
                JsonObject(mapOf("public" to JsonPrimitive("SENSITIVE_SCREEN_CANARY")))
            }
        }
    }

    private suspend fun enable(
        inquiry: Inquiry,
        level: TraceLevel,
        retention: TraceDetailRetention = TraceDetailRetention(),
    ) {
        app.applicationInfo.flags = app.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        inquiry.traces.configureDetails(app, level, review, retention)
    }

    private fun detailFiles() = records.resolve("trace-details").listFiles().orEmpty()

    private suspend fun export(inquiry: Inquiry, id: String, level: TraceLevel = TraceLevel.Standard): String {
        val output = ByteArrayOutputStream()
        assertTrue(inquiry.traces.export(id, output, level))
        return output.toByteArray().decodeToString()
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> =
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes())
                }
            }
        }

    private fun assertCanariesAbsent(vararg documents: String) {
        documents.forEach { document ->
            listOf("CREDENTIAL_CANARY", "RAW_OCR_CANARY", "SENSITIVE_SCREEN_CANARY").forEach {
                assertFalse("Export contains $it", document.contains(it))
            }
        }
    }

    private suspend fun assertRejected(block: suspend () -> Unit) {
        assertTrue(runCatching { block() }.exceptionOrNull() is IllegalStateException)
    }
}
