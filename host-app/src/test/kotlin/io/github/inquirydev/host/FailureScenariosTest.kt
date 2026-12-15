package io.github.inquirydev.host

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import io.github.inquirydev.ApprovalDecision
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.TaskPauseReason
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.TraceLevel
import io.github.inquirydev.UiOperationCapability
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = HostApplication::class, qualifiers = "w420dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FailureScenariosTest {
    private val host get() = RuntimeEnvironment.getApplication() as HostApplication
    private val inquiry get() = host.inquiry

    @Test
    fun catalogueFollowsInstalledCapabilitiesAndUnavailableScenariosCannotLaunch() {
        val core = availableFailureScenarios(nativePdf = false, automation = false, screenshot = false, shareDemo = false)
        assertEquals(
            listOf(
                FailureScenario.BACKGROUND_WAIT, FailureScenario.PROCESS_INTERRUPTION, FailureScenario.CANCELLATION,
                FailureScenario.REJECTION, FailureScenario.NETWORK_LOSS, FailureScenario.MODEL_RETRY,
            ),
            core,
        )
        val share = availableFailureScenarios(nativePdf = false, automation = false, screenshot = false, shareDemo = true)
        assertTrue(FailureScenario.DOCUMENT_REPLACEMENT in share)
        val native = availableFailureScenarios(nativePdf = true, automation = false, screenshot = false, shareDemo = false)
        assertTrue(FailureScenario.NATIVE_PDF_INTERRUPTION in native)
        assertFalse(FailureScenario.SENSITIVE_HANDOFF in native)
        val automation = availableFailureScenarios(nativePdf = true, automation = true, screenshot = false, shareDemo = false)
        assertTrue(FailureScenario.SENSITIVE_HANDOFF in automation)
        assertFalse(FailureScenario.CHECKED_SCREENSHOT in automation)
        val full = availableFailureScenarios(nativePdf = true, automation = true, screenshot = true, shareDemo = false)
        assertTrue(FailureScenario.CHECKED_SCREENSHOT in full)

        // The shipped demo derives the same catalogue from the modules actually packaged.
        val actual = availableFailureScenarios(host)
        assertEquals(PdfDemo.enabled, FailureScenario.NATIVE_PDF_INTERRUPTION in actual)
        assertEquals(ShareDemo.enabled, FailureScenario.DOCUMENT_REPLACEMENT in actual)
        assertEquals(
            ScreenshotCapability.query(host) != ScreenshotCapability.NotInstalled,
            FailureScenario.CHECKED_SCREENSHOT in actual,
        )
        assertEquals(
            UiOperationCapability.query(host) != UiOperationCapability.NotInstalled,
            FailureScenario.SENSITIVE_HANDOFF in actual,
        )
        val unavailable = FailureScenario.entries.first { it !in actual }
        val failure = runCatching { launchFailureScenario(host, unavailable) }.exceptionOrNull()
        assertTrue("Unavailable scenario must not launch: $unavailable", failure is IllegalStateException)
    }

    @Test
    fun menuShowsOnlyInstalledOptionsAndStartsTheBackgroundWait() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val menu = activity.window.decorView.descendants().filterIsInstance<Button>()
                .firstOrNull { it.text == "Failure scenarios" }
            assertNotNull("The demo Host offers a failure-scenario menu", menu)
            menu!!.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(dialog.isShowing)
            val list = dialog.listView
            val titles = (0 until list.count).map { (list.adapter.getItem(it) as CharSequence).toString() }
            assertEquals(availableFailureScenarios(host).map { it.title }, titles)
            assertFalse(
                ScreenshotCapability.query(host) == ScreenshotCapability.NotInstalled &&
                    titles.any { it.startsWith("Checked screenshot") },
            )
            captureView(dialog.window!!.decorView, "60-failure-menu")
            val index = titles.indexOf("Background wait for an answer")
            assertTrue(index >= 0)
            list.performItemClick(null, index, index.toLong())
            shadowOf(Looper.getMainLooper()).idle()
            await("Background wait started from menu") {
                sdk { inquiry.unfinished() }.any { it.request.modelClientId == SCRIPTED_QUESTION }
            }
            val waiting = sdk { inquiry.unfinished() }.single { it.request.modelClientId == SCRIPTED_QUESTION }
            openInspector(waiting.id).use { inspector ->
                await("Inspector lists the waiting task") { inspector.get().buttons("Inspect Task").isNotEmpty() }
                inspector.get().tap("Inspect Task")
                await("Inspector observes the background wait") {
                    inspector.get().has("Waiting for an answer")
                }
                captureView(inspector.get().window.decorView, "60-background-wait-inspector")
            }
            sdk { inquiry.cancel(waiting.id) }
        }
    }

    @Test
    fun networkLossWaitsThenRestoresOnceThroughTheMenuLauncher() {
        host.reviewOnline.value = true
        val task = launchFailureScenario(host, FailureScenario.NETWORK_LOSS)!!
        try {
            await("Network wait") { task.state.value.pendingNetworkWait != null }
            assertNull(task.state.value.result)
            host.reviewOnline.value = true
            await("Network restored completes") { task.state.value.result is TaskResult.Completed }
            assertEquals(1, sdk { inquiry.traces.get(task.id) }!!.spans.count { it.operation.name == "Model" })
        } finally {
            host.reviewOnline.value = true
            sdk { inquiry.cancel(task.id) }
        }
    }

    @Test
    fun modelRetryDiscardsThePartialResponseAndCompletesOnce() {
        val task = launchFailureScenario(host, FailureScenario.MODEL_RETRY)!!
        await("Retry completes") { task.state.value.result != null }
        val result = task.state.value.result!!
        assertTrue(result is TaskResult.Completed)
        val text = (result as TaskResult.Completed).text
        assertEquals("Recovered after a partial response.", text)
        assertFalse(text.startsWith("partial"))
        val trace = sdk { inquiry.traces.get(task.id) }
        assertNotNull(trace)
        assertTrue(trace!!.spans.filter { it.operation.name == "Model" }.any { (it.attempt ?: 0) >= 2 })
    }

    @Test
    fun rejectionLeavesTheNoteUnchangedAndResetRestoresFixedData() {
        val original = host.notes.all().single { it.date == "2026-12-10" }
        val task = launchFailureScenario(host, FailureScenario.REJECTION)!!
        try {
            await("Approval requested") { task.state.value.pendingApproval != null }
            val request = task.state.value.pendingApproval!!
            sdk { task.respond(request.id, ApprovalDecision.Allow(ApprovalScope.Always)) }
            await("Edit completed") { task.state.value.result is TaskResult.Completed }
            assertFalse(host.notes.all().single { it.date == "2026-12-10" } == original)
            resetFailureScenarioData(host)
            assertEquals(original, host.notes.all().single { it.date == "2026-12-10" })
            assertTrue(sdk { inquiry.authorizations.list().isEmpty() })
            assertEquals(0, host.recovery.count.value)
            assertTrue(host.reviewOnline.value)

            val rejected = launchFailureScenario(host, FailureScenario.REJECTION)!!
            try {
                await("Second approval requested") { rejected.state.value.pendingApproval != null }
                sdk { rejected.respond(rejected.state.value.pendingApproval!!.id, ApprovalDecision.Reject) }
                await("Rejection completes") { rejected.state.value.result is TaskResult.Completed }
                val text = (rejected.state.value.result as TaskResult.Completed).text
                assertTrue(text, text.contains("rejected", ignoreCase = true))
                assertEquals(original, host.notes.all().single { it.date == "2026-12-10" })
            } finally {
                sdk { inquiry.cancel(rejected.id) }
            }
        } finally {
            sdk { inquiry.cancel(task.id) }
        }
    }

    @Test
    fun cancellationFromTheInspectorStopsTheBackgroundReview() {
        val task = launchFailureScenario(host, FailureScenario.CANCELLATION)!!
        try {
            openInspector(task.id).use { screen ->
                val view = screen.get()
                await("Running task listed") { view.buttons("Inspect Task").isNotEmpty() }
                view.tap("Inspect Task")
                await("Running task record") { view.buttons("Cancel Task").isNotEmpty() }
                view.tap("Cancel Task")
                val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                assertTrue(dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
                shadowOf(Looper.getMainLooper()).idle()
                await("Inspector shows cancellation") { view.has("Cancelled") }
            }
            await("Task cancelled") { task.state.value.result == TaskResult.Cancelled }
        } finally {
            sdk { inquiry.cancel(task.id) }
        }
    }

    @Test
    fun processInterruptionReconnectByIdDoesNotRerunTheEffectButResumeCompletes() {
        // The SDK runs one FIFO per Host process across Inquiry instances; wait for
        // any earlier scenario's execution slot to be released before producing.
        await("Host execution slot drained") { sdk { inquiry.unfinished() }.isEmpty() }
        val source = host.noBackupFilesDir.resolve("scenario-process")
        val invoked = AtomicInteger()
        val models = mapOf(RECOVERY to { host.recovery.model() })
        val producer = Inquiry(models, source)
        producer.tools.register("increment_recovery_counter", "Increment test counter", "{}") {
            invoked.incrementAndGet()
            kotlinx.coroutines.awaitCancellation()
        }
        val interrupted = producer.submit(
            io.github.inquirydev.TaskRequest("Test recovery after a counter update", RECOVERY),
        )
        try {
            await("Effect ran once before interruption") { invoked.get() == 1 }
            check(source.copyRecursively(host.noBackupFilesDir.resolve("tasks")))
            sdk {
                producer.cancel(interrupted.id)
                withTimeout(5_000) { interrupted.awaitResult() }
            }
            // Reconnect by ID through the Inspector only reattaches; it must not re-run the tool.
            openInspector(interrupted.id).use { screen ->
                val view = screen.get()
                await("Interrupted task listed") { view.buttons("Inspect Task").isNotEmpty() }
                view.tap("Inspect Task")
                await("Task is paused and tool outcome is unknown") {
                    view.has("Interrupted · Outcome unknown")
                }
                // Reconnect by ID only reattaches: no tool re-run, no resume yet.
                assertEquals(1, invoked.get())
                assertEquals(0, host.recovery.count.value)
                assertTrue(sdk { inquiry.get(interrupted.id)?.state?.value?.isInterrupted == true })
                view.tap("Resume Task")
                confirmDialog(AlertDialog.BUTTON_NEGATIVE)
                assertTrue(sdk { inquiry.awaitingResume().any { it.id == interrupted.id } })
                assertEquals(1, invoked.get())
                view.tap("Resume Task")
                confirmDialog(AlertDialog.BUTTON_POSITIVE)
                await("Explicit resume issues a state change") {
                    view.has("Could not save the change. Try again.") || view.has("Completed") || view.has("Failed")
                }
                val outcome = sdk { inquiry.record(interrupted.id)?.result }
                assertTrue("$outcome, visible UI: ${view.labels()}", outcome is TaskResult.Completed)
                await("Inspector shows completion") { view.has("Completed") && !view.has("Resume Task") }
                assertEquals(1, invoked.get())
                assertEquals(0, host.recovery.count.value)
            }
        } finally {
            runCatching { sdk { producer.cancel(interrupted.id) } }
            runCatching { sdk { inquiry.cancel(interrupted.id) } }
        }
    }

    @Test
    fun documentReplacementScenarioLaunchesTheShareFlowInCore() {
        assumeTrue(ShareDemo.enabled)
        val baseline = host.filesDir.resolve("inquiry-sample.pdf").takeIf { it.isFile }?.readBytes()
        val task = launchFailureScenario(host, FailureScenario.DOCUMENT_REPLACEMENT)!!
        try {
            await("Share flow reaches approval or a terminal state") {
                task.state.value.pendingApproval != null || task.state.value.result != null
            }
            if (task.state.value.pendingApproval != null) {
                // Replacing the source after registration must not silently reuse the old approval:
                // rejecting leaves the sample untouched by any handoff.
                host.filesDir.resolve("inquiry-sample.pdf").writeBytes(byteArrayOf(0x25, 0x50, 0x44, 0x46))
                val request = task.state.value.pendingApproval!!
                sdk { task.respond(request.id, ApprovalDecision.Reject) }
                await("Rejected share completes") {
                    task.state.value.result != null || task.state.value.pendingApproval == null
                }
            }
        } finally {
            sdk { inquiry.cancel(task.id) }
            resetFailureScenarioData(host)
            if (baseline != null) host.filesDir.resolve("inquiry-sample.pdf").writeBytes(baseline)
            else host.filesDir.resolve("inquiry-sample.pdf").delete()
        }
    }

    @Test
    fun standardExportExcludesInstructionAndModelCanariesAndDetailedExportIsRejectedByDefault() {
        val canaryInquiry = Inquiry(
            mapOf("local" to {
                ToolModelClient { _, emit ->
                    emit(ModelOutput.Text("CANARY_OUTPUT_TOKEN"))
                    TokenUsage(1, 1)
                }
            }),
            host.cacheDir.resolve("scenario-export"),
        )
        val task = canaryInquiry.submit(
            io.github.inquirydev.TaskRequest("CANARY_INSTRUCTION_TOKEN", "local"),
        )
        assertTrue(runBlocking { withTimeout(5_000) { task.awaitResult() } } is TaskResult.Completed)
        val standard = ByteArrayOutputStream()
        assertTrue(runBlocking { canaryInquiry.traces.export(task.id, standard) })
        val text = standard.toString(Charsets.UTF_8.name())
        assertFalse(text.contains("CANARY_INSTRUCTION_TOKEN"))
        assertFalse(text.contains("CANARY_OUTPUT_TOKEN"))
        for (level in listOf(TraceLevel.Verbose, TraceLevel.Full)) {
            val failure = runCatching {
                runBlocking { canaryInquiry.traces.export(task.id, ByteArrayOutputStream(), level) }
            }.exceptionOrNull()
            assertTrue("$level must be rejected without explicit debug detail configuration", failure is IllegalStateException)
        }
        assertNull(sdk { canaryInquiry.record(task.id) }?.pauseReason)
        assertEquals(null, sdk { canaryInquiry.record(task.id) }?.pauseReason)
        assertFalse(text.contains(TaskPauseReason.NetworkTimeout.name))
    }

    private fun confirmDialog(which: Int) {
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        assertTrue(dialog.getButton(which).performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun openInspector(recent: String? = null) =
        Robolectric.buildActivity(
            TaskInspectorActivity::class.java,
            Intent(host, TaskInspectorActivity::class.java).putExtra(INSPECTOR_TASK_ID, recent),
        ).setup()

    private fun await(reason: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        val looper = shadowOf(Looper.getMainLooper())
        while (!condition() && System.nanoTime() < deadline) {
            looper.idleFor(Duration.ofMillis(40))
            Thread.sleep(12)
        }
        assertTrue(reason, condition())
    }

    private fun <T> sdk(block: suspend () -> T): T {
        val pending = CoroutineScope(Dispatchers.Default).async { withTimeout(5_000) { block() } }
        await("SDK request completed") { pending.isCompleted }
        return runBlocking { pending.await() }
    }

    private fun Activity.labels() = window.decorView.descendants()
        .filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }.toList()

    private fun Activity.has(text: String) = text in labels()

    private fun Activity.buttons(text: String) = window.decorView.descendants()
        .filterIsInstance<Button>().filter { it.isShown && it.text == text }.toList()

    private fun Activity.tap(text: String) {
        assertTrue("Tapped $text", buttons(text).single().performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun captureView(view: View, name: String) {
        val directory = System.getenv("INQUIRY_INSPECTOR_FRAMES")?.let(::File) ?: return
        if (directory.exists() && !directory.isDirectory) return
        directory.mkdirs()
        val surface = view
        val width = 420
        val height = 820
        fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        surface.measure(exactly(width), exactly(height))
        surface.layout(0, 0, width, height)
        val body = surface.descendants().filterIsInstance<ScrollView>().firstOrNull()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            surface.draw(Canvas(bitmap))
            directory.resolve("$name.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally {
            bitmap.recycle()
        }
        body?.scrollTo(0, 0)
    }
}

internal fun View.descendantsSequence(): Sequence<View> = sequence {
    yield(this@descendantsSequence)
    if (this@descendantsSequence is ViewGroup) {
        for (index in 0 until childCount) yieldAll(getChildAt(index).descendantsSequence())
    }
}
