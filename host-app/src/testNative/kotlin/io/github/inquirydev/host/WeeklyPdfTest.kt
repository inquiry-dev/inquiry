package io.github.inquirydev.host

import android.app.NotificationManager
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import io.github.inquirydev.FileReadResult
import io.github.inquirydev.FileRef
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolExchange
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.ToolResult
import io.github.inquirydev.nativebridge.NativeHostTools
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE, application = HostApplication::class)
class WeeklyPdfTest {
    @Before
    fun useTheDesktopNativeFixture() {
        assumeTrue("Build the desktop JNI fixture and set fixtureNativeLibraryPath",
            java.lang.Boolean.getBoolean("weeklyPdfNativeFixture"))
    }

    @Test
    fun completedSummaryProducesAPdfInTheSameConversationAfterTheActivityStops() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { screen ->
            val activity = screen.get()
            val app = activity.application as HostApplication
            val notifications = app.getSystemService(NotificationManager::class.java)
            activity.findViewById<Button>(R.id.summarize_meetings).performClick()
            await { activity.findViewById<TextView>(R.id.result).text.startsWith("Completed") }
            assertEquals(
                "2 meeting notes this week\n2026-12-07 · review sketches\n2026-12-13 · confirm delivery",
                activity.findViewById<TextView>(R.id.reply).text.toString(),
            )
            val export = activity.findViewById<Button>(R.id.create_weekly_pdf)
            assertNotNull("The Native Host App offers PDF generation after summarizing", export)
            assertTrue(export.isEnabled && export.isShown)
            export.performClick()
            val intent = checkNotNull(shadowOf(app).nextStartedService)
            val service = Robolectric.buildService(ReviewService::class.java, intent).create()
            screen.pause().stop()
            try {
                service.get().onStartCommand(intent, 0, 1)
                service.get().onStartCommand(intent, 0, 2)
                assertEquals(1, notifications.activeNotifications.size)
                await { app.lastPdfTaskId != null }
                val task = sdk { checkNotNull(app.inquiry.get(checkNotNull(app.lastPdfTaskId))) }
                val result = sdk { task.awaitResult() } as TaskResult.Completed
                val parent = sdk { app.inquiry.record(checkNotNull(task.previousTaskId))!! }
                assertEquals(parent.conversationId, task.conversationId)
                assertEquals("Weekly meeting PDF created.", result.text)
                val id = result.fileIds.single()
                val opened = sdk { app.inquiry.conversations.files(task.conversationId).openRead(id) }
                val bytes = (opened as FileReadResult.Opened).stream.use { it.readBytes() }
                assertTrue(bytes.decodeToString().startsWith("%PDF-1.4"))
                System.getProperty("weeklyPdfOutput")?.let { File(it).writeBytes(bytes) }
                val pdfExchange = sdk { app.inquiry.record(task.id) }!!.steps.flatMap { it.exchanges }.single()
                assertEquals("weekly_pdf", pdfExchange.call.name)
                assertEquals(
                    FileRef(id, "weekly-meetings.pdf", "application/pdf", bytes.size.toLong()),
                    Json.decodeFromJsonElement<FileRef>(checkNotNull(pdfExchange.result.value)),
                )
                await { notifications.activeNotifications.isEmpty() }
                screen.restart().start().resume()
                await { activity.findViewById<TextView>(R.id.result).text.contains(id) }

                // Run the C probe in the same persistent store and continue the same Conversation.
                val probe = Inquiry(mapOf("probe" to { probeModel() }), app.noBackupFilesDir.resolve("tasks"))
                assertTrue(PdfFileProbe().register(NativeHostTools(probe.tools)))
                val request = TaskRequest("inspect_pdf\n{\"id\":\"$id\"}", "probe")
                val foreign = sdk { probe.submit(request).awaitResult() } as TaskResult.Completed
                assertEquals("Descriptor ownership check failed", foreign.text)
                val inspect = sdk {
                    probe.followUp(task.id, request)
                } as FollowUpResult.Started
                val inspection = sdk { inspect.task.awaitResult() } as TaskResult.Completed
                assertEquals(bytes.toHexString(), inspection.text)
                assertEquals(FileReadResult.Unavailable, sdk { app.inquiry.conversations.files(task.conversationId).openRead(id) })
            } finally {
                service.destroy()
            }
        }
    }

    @Test
    fun unsupportedSummaryProducesNoFileAndDoesNotRetry() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as HostApplication
        app.notes.save(null, Note("2026-12-09", "Team meeting — 討論"))
        val summary = app.inquiry.submit(TaskRequest(SUMMARIZE_MEETINGS, SCRIPTED))
        assertTrue(summary.awaitResult() is TaskResult.Completed)
        val started = app.inquiry.followUp(summary.id, TaskRequest(CREATE_WEEKLY_PDF, WEEKLY_PDF_MODEL))
            as FollowUpResult.Started
        val result = started.task.awaitResult() as TaskResult.Completed
        assertTrue(result.text.contains("using Western European text"))
        assertTrue(result.fileIds.isEmpty())
        val record = checkNotNull(app.inquiry.record(started.task.id))
        assertEquals(listOf("weekly_pdf"), record.steps.flatMap { it.exchanges }.map { it.call.name })
    }

    @Test
    fun resumedPdfModelReportsInterruptedToolOutcomeWithoutCallingItAgain() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as HostApplication
        val model = PdfDemo.models(app).getValue(WEEKLY_PDF_MODEL)()
        val output = mutableListOf<ModelOutput>()
        val exchange = ToolExchange(ToolCall("weekly-pdf", "weekly_pdf", "{}"), ToolResult(interrupted = true))
        model.generate(ModelRequest(CREATE_WEEKLY_PDF, emptyList(), listOf(exchange))) { output.add(it) }
        assertEquals(listOf(ModelOutput.Text("PDF creation was interrupted. Its outcome is unknown.")), output)
    }

    @Test
    fun nativeImportPreservesSourceOwnershipAndRollsBackFailedOrCancelledCalls() {
        val probe = PdfFileProbe()
        val inquiry = Inquiry(mapOf("probe" to { probeModel() }))
        assertTrue(probe.register(NativeHostTools(inquiry.tools)))
        val source = File.createTempFile("inquiry-source-", ".txt")
        try {
            source.writeText("prefix")
            for (outcome in listOf("success", "failure", "cancel")) {
                val previous = probe.pending()
                val task = inquiry.submit(TaskRequest("pending_import\n{}", "probe"))
                await { probe.pending() != previous }
                val call = probe.pending()
                val files = inquiry.conversations.files(task.conversationId)
                assertEquals("", probe.importFile(call, source.path, 1))
                assertEquals("", probe.importFile(call, source.path, 2))
                val id = checkNotNull(probe.importFile(call, source.path, 0))
                val opened = runBlocking { files.openRead(id) } as FileReadResult.Opened
                assertEquals("refix", opened.stream.use { it.readBytes().decodeToString() })
                assertEquals("prefix", source.readText())
                if (outcome == "cancel") {
                    assertTrue(runBlocking { inquiry.cancel(task.id) })
                    assertEquals(TaskResult.Cancelled, runBlocking { task.awaitResult() })
                    assertFalse(probe.finish(call, true))
                } else {
                    assertTrue(probe.finish(call, outcome == "success"))
                    val result = runBlocking { task.awaitResult() } as TaskResult.Completed
                    if (outcome == "success") {
                        assertEquals("ok", result.text)
                        assertEquals(listOf(id), result.fileIds)
                        val retained = runBlocking { files.openRead(id) } as FileReadResult.Opened
                        retained.stream.close()
                        continue
                    }
                    assertEquals("Probe failed", result.text)
                    assertTrue(result.fileIds.isEmpty())
                }
                assertEquals(FileReadResult.Unavailable, runBlocking { files.openRead(id) })
                assertEquals("", probe.importFile(call, source.path, 0))
            }
        } finally {
            source.delete()
        }
    }

    private fun probeModel() = ToolModelClient { request, emit ->
        if (request.history.isEmpty()) {
            val (name, args) = request.instruction.split('\n', limit = 2)
            emit(ModelOutput.Call(ToolCall("probe", name, args)))
        } else {
            val result = request.history.single().result
            emit(ModelOutput.Text(result.error ?: result.value.toString().removeSurrounding("\"")))
        }
        TokenUsage(0, 0)
    }

    private fun <T> sdk(block: suspend () -> T): T {
        // A service or Activity may need the main looper to complete its SDK read.
        val pending = CoroutineScope(Dispatchers.Default).async { block() }
        try {
            await { pending.isCompleted }
            return runBlocking { pending.await() }
        } finally {
            pending.cancel()
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for the Native Host App", condition())
    }
}

private class PdfFileProbe {
    init {
        System.loadLibrary("inquiry_weekly_pdf")
    }

    external fun register(registry: NativeHostTools): Boolean
    external fun pending(): Long
    external fun importFile(call: Long, path: String, mode: Int): String?
    external fun finish(call: Long, success: Boolean): Boolean
}
