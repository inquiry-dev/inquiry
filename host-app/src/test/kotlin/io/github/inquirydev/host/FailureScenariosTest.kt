package io.github.inquirydev.host

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.view.accessibility.AccessibilityManager
import org.robolectric.util.ReflectionHelpers
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.content.pm.ApplicationInfo
import io.github.inquirydev.ApprovalDecision
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.FileReadResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.SpanError
import io.github.inquirydev.SpanOperation
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskPauseReason
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.TraceDetailKind
import io.github.inquirydev.TraceDetailReview
import io.github.inquirydev.TraceLevel
import io.github.inquirydev.UiOperationCapability
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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
            try {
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
            } finally {
                // The waiting Task holds the process-wide FIFO slot until cancelled. The screen saves
                // the launched ID, so cleanup does not depend on the queries that may have failed.
                val launched = Bundle().also { controller.saveInstanceState(it) }.getString("taskId")
                launched?.let { sdk { inquiry.cancel(it) } }
            }
        }
    }

    @Test
    fun networkLossMenuCanRestoreWhileTheTaskIsWaiting() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val restore = activity.findViewById<Button>(R.id.restore_network)
            assertFalse(restore.isShown)
            activity.window.decorView.descendants().filterIsInstance<Button>()
                .single { it.text == "Failure scenarios" }.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val list = (ShadowDialog.getLatestDialog() as AlertDialog).listView
            val index = (0 until list.count).single { list.adapter.getItem(it).toString() == "Network loss and restore" }
            try {
                list.performItemClick(null, index, index.toLong())
                await("Scenario is waiting for a connection") {
                    activity.findViewById<TextView>(R.id.progress).text == "Waiting for a connection"
                }
                assertTrue("A user must be able to restore the simulated connection", restore.isShown && restore.isEnabled)
                assertTrue(restore.performClick())
                await("Connection is restored and control is hidden") { host.reviewOnline.value && !restore.isShown }
            } finally {
                host.reviewOnline.value = true
                val id = Bundle().also { controller.saveInstanceState(it) }.getString("taskId")
                id?.let { sdk { inquiry.cancel(it) } }
            }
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

    @Test
    fun catalogueIncludesNewBranchesOnlyWithTheirCapability() {
        val core = availableFailureScenarios(nativePdf = false, automation = false, screenshot = false, shareDemo = false)
        assertFalse(FailureScenario.DOCUMENT_INVALIDATION in core)
        assertFalse(FailureScenario.SCREENSHOT_REFUSED in core)
        assertFalse(FailureScenario.SCREENSHOT_INITIALIZATION_FAILURE in core)
        assertFalse(FailureScenario.SCREENSHOT_TIMEOUT in core)
        assertFalse(FailureScenario.SCREENSHOT_LATE_RESULT in core)
        val share = availableFailureScenarios(nativePdf = false, automation = false, screenshot = false, shareDemo = true)
        assertTrue(FailureScenario.DOCUMENT_INVALIDATION in share)
        val full = availableFailureScenarios(nativePdf = true, automation = true, screenshot = true, shareDemo = false)
        assertTrue(FailureScenario.SCREENSHOT_REFUSED in full)
        assertTrue(FailureScenario.SCREENSHOT_INITIALIZATION_FAILURE in full)
        assertTrue(FailureScenario.SCREENSHOT_TIMEOUT in full)
        assertTrue(FailureScenario.SCREENSHOT_LATE_RESULT in full)
    }

    @Test
    fun sensitiveHandoffMenuScenarioKeepsCanariesOutAndReopenByIdDoesNotRerun() {
        assumeTrue(runCatching { Class.forName("io.github.inquirydev.ui.ScreenObservationService") }.isSuccess)
        installShadowCapability(screenshot = false)
        assumeTrue(UiOperationCapability.query(host) != UiOperationCapability.NotInstalled)
        FailureScenarioFakes.reset()
        val task = launchFailureScenario(host, FailureScenario.SENSITIVE_HANDOFF)!!
        try {
            await("Sensitive scenario completes") { task.state.value.result != null }
            val result = task.state.value.result!!
            assertTrue(result is TaskResult.Completed)
            val text = (result as TaskResult.Completed).text
            assertTrue(text, text.contains("verification_code"))
            assertFalse(text.contains(SENSITIVE_FIELD_CANARY))
            assertEquals(1, FailureScenarioFakes.sensitiveCalls.get())
            val trace = sdk { inquiry.traces.get(task.id) }
            assertNotNull(trace)
            assertTrue(trace!!.spans.any { it.operation == SpanOperation.Tool && it.toolName == "scenario_sensitive_screen" })
            val exported = ByteArrayOutputStream().also { assertTrue(runBlocking { inquiry.traces.export(task.id, it) }) }
                .toString(Charsets.UTF_8.name())
            assertFalse(exported.contains(SENSITIVE_FIELD_CANARY))
            assertFalse(FailureScenarioFakes.modelRequests.joinToString().contains(SENSITIVE_FIELD_CANARY))
            assertTrue(FailureScenarioFakes.modelRequests.last().contains("verification_code"))
            val recordText = host.noBackupFilesDir.resolve("tasks").resolve("${task.id}.json").readText()
            assertFalse(recordText.contains(SENSITIVE_FIELD_CANARY))
            // Simulated restart: reopen a copy of the records by Task ID only.
            val reopenedDir = host.noBackupFilesDir.resolve("scenario-sensitive-restart-${UUID.randomUUID()}")
            assertTrue(host.noBackupFilesDir.resolve("tasks").copyRecursively(reopenedDir))
            val reopened = Inquiry(host, DeveloperMenu.models(), reopenedDir)
            DeveloperMenu.installScenarioTools(reopened)
            val saved = requireNotNull(sdk { reopened.get(task.id) })
            assertNotNull(saved.state.value.result)
            assertEquals(1, FailureScenarioFakes.sensitiveCalls.get())
            assertFalse(sdk { reopened.record(task.id) }.toString().contains(SENSITIVE_FIELD_CANARY))
            val reopenedTrace = sdk { reopened.traces.get(task.id) }
            assertTrue(reopenedTrace!!.spans.any { it.operation == SpanOperation.Tool })
        } finally {
            sdk { inquiry.cancel(task.id) }
            FailureScenarioFakes.reset()
        }
    }

    @Test
    fun checkedScreenshotRefusedMenuScenarioReportsReasonInTraceWithoutImage() {
        assumeTrue(runCatching { Class.forName("io.github.inquirydev.ui.screenshot.UiScreenshot") }.isSuccess); installShadowCapability(screenshot = true); assumeTrue(ScreenshotCapability.query(host) != ScreenshotCapability.NotInstalled)
        FailureScenarioFakes.reset()
        val task = launchFailureScenario(host, FailureScenario.SCREENSHOT_REFUSED)!!
        try {
            await("Refused screenshot completes") { task.state.value.result != null }
            val text = (task.state.value.result as TaskResult.Completed).text
            assertTrue(text, text.contains("screenshot_not_installed"))
            assertFalse(text.contains(IMAGE_PAYLOAD_CANARY))
            val trace = sdk { inquiry.traces.get(task.id) }!!
            val tool = trace.spans.single { it.operation == SpanOperation.Tool }
            assertEquals(SpanError.ToolFailure, tool.error)
            val exported = ByteArrayOutputStream().also { assertTrue(runBlocking { inquiry.traces.export(task.id, it) }) }
                .toString(Charsets.UTF_8.name())
            assertTrue(exported.contains("Tool"))
            assertTrue(exported.contains("ToolFailure"))
            assertFalse(exported.contains(IMAGE_PAYLOAD_CANARY))
            assertFalse(FailureScenarioFakes.modelRequests.joinToString().contains(IMAGE_PAYLOAD_CANARY))
        } finally {
            sdk { inquiry.cancel(task.id) }
            FailureScenarioFakes.reset()
        }
    }

    @Test
    fun checkedScreenshotInitializationFailureMenuScenarioReportsReasonInTraceWithoutImage() {
        assumeTrue(runCatching { Class.forName("io.github.inquirydev.ui.screenshot.UiScreenshot") }.isSuccess); installShadowCapability(screenshot = true); assumeTrue(ScreenshotCapability.query(host) != ScreenshotCapability.NotInstalled)
        FailureScenarioFakes.reset()
        val task = launchFailureScenario(host, FailureScenario.SCREENSHOT_INITIALIZATION_FAILURE)!!
        try {
            await("Init-failure screenshot completes") { task.state.value.result != null }
            val text = (task.state.value.result as TaskResult.Completed).text
            assertTrue(text, text.contains("ocr_initialization_failed"))
            val trace = sdk { inquiry.traces.get(task.id) }!!
            assertEquals(SpanError.ToolFailure, trace.spans.single { it.operation == SpanOperation.Tool }.error)
            assertFalse(FailureScenarioFakes.modelRequests.joinToString().contains(IMAGE_PAYLOAD_CANARY))
        } finally {
            sdk { inquiry.cancel(task.id) }
            FailureScenarioFakes.reset()
        }
    }

    @Test(timeout = 60_000)
    fun checkedScreenshotTimeoutMenuScenarioReportsEightSecondReasonInTraceWithoutImage() {
        assumeTrue(runCatching { Class.forName("io.github.inquirydev.ui.screenshot.UiScreenshot") }.isSuccess); installShadowCapability(screenshot = true); assumeTrue(ScreenshotCapability.query(host) != ScreenshotCapability.NotInstalled)
        FailureScenarioFakes.reset()
        val task = launchFailureScenario(host, FailureScenario.SCREENSHOT_TIMEOUT)!!
        try {
            await("Timeout screenshot completes") { task.state.value.result != null }
            val text = (task.state.value.result as TaskResult.Completed).text
            assertTrue(text, text.contains("screenshot_timeout"))
            assertFalse(text.contains(IMAGE_PAYLOAD_CANARY))
            val trace = sdk { inquiry.traces.get(task.id) }!!
            val tool = trace.spans.single { it.operation == SpanOperation.Tool }
            assertEquals(SpanError.ToolFailure, tool.error)
            assertTrue("Tool span should cover the 8s limit: ${tool.durationMillis}", (tool.durationMillis ?: 0) >= 7_000)
            assertFalse(FailureScenarioFakes.modelRequests.joinToString().contains(IMAGE_PAYLOAD_CANARY))
        } finally {
            sdk { inquiry.cancel(task.id) }
            FailureScenarioFakes.reset()
        }
    }

    @Test(timeout = 60_000)
    fun checkedScreenshotLateResultMenuScenarioNeverReachesTheModel() {
        assumeTrue(runCatching { Class.forName("io.github.inquirydev.ui.screenshot.UiScreenshot") }.isSuccess); installShadowCapability(screenshot = true); assumeTrue(ScreenshotCapability.query(host) != ScreenshotCapability.NotInstalled)
        FailureScenarioFakes.reset()
        val task = launchFailureScenario(host, FailureScenario.SCREENSHOT_LATE_RESULT)!!
        try {
            await("Late-result screenshot completes") { task.state.value.result != null }
            val text = (task.state.value.result as TaskResult.Completed).text
            assertTrue(text, text.contains("screenshot_timeout"))
            assertFalse(text.contains(LATE_IMAGE_CANARY))
            // The fake recognizer finishes after the deadline; its result is discarded.
            await("Late recognizer finished") { FailureScenarioFakes.lateCompleted }
            assertFalse(FailureScenarioFakes.modelRequests.joinToString().contains(LATE_IMAGE_CANARY))
            val trace = sdk { inquiry.traces.get(task.id) }!!
            assertEquals(SpanError.ToolFailure, trace.spans.single { it.operation == SpanOperation.Tool }.error)
        } finally {
            sdk { inquiry.cancel(task.id) }
            FailureScenarioFakes.reset()
        }
    }

    @Test
    fun documentInvalidationMenuScenarioReleasesTheFileIdOnceWithoutDuplicateRead() {
        assumeTrue(ShareDemo.enabled)
        FailureScenarioFakes.reset()
        val task = launchFailureScenario(host, FailureScenario.DOCUMENT_INVALIDATION)!!
        try {
            await("Document invalidation completes") { task.state.value.result != null }
            val result = task.state.value.result!!
            assertTrue(result is TaskResult.Completed)
            val text = (result as TaskResult.Completed).text
            assertTrue(text, text.contains("invalidated", ignoreCase = true))
            assertEquals(1, FailureScenarioFakes.documentReads.get())
            assertEquals(1, FailureScenarioFakes.documentCreated.get())
            val trace = sdk { inquiry.traces.get(task.id) }!!
            assertTrue(trace.spans.any { it.operation == SpanOperation.Tool && it.toolName == "scenario_document" })
            val record = sdk { inquiry.record(task.id) }!!
            val fileId = record.steps.flatMap { it.exchanges }.last().result.value?.let {
                kotlinx.serialization.json.Json.parseToJsonElement(it.toString()).jsonObject["fileId"]
                    ?.let { e -> (e as? JsonPrimitive)?.content }
            }
            if (fileId != null) {
                val files = inquiry.conversations.files(task.conversationId)
                assertTrue(sdk { files.openRead(fileId) } is FileReadResult.Unavailable)
            }
            assertFalse(text.contains(DOCUMENT_CONTENT_CANARY))
        } finally {
            sdk { inquiry.cancel(task.id) }
            FailureScenarioFakes.reset()
        }
    }

    @Test
    fun crossModuleLeakCheckCoversVerboseFullEventsModelInputAndPersistedHistory(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.flags = app.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        val recordsRoot = app.noBackupFilesDir.resolve("failure-leak-${UUID.randomUUID()}")
        val modelRequests = mutableListOf<String>()
        val client = ToolModelClient { request: ModelRequest, emit ->
            modelRequests += request.toString()
            if (request.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("a", "leak_private",
                    """{"public":"PUBLIC_ARG","private":"HOST_TOOL_PRIVATE_CANARY"}""")))
                emit(ModelOutput.Call(ToolCall("b", "leak_screen", "{}")))
                emit(ModelOutput.Call(ToolCall("c", "leak_document", "{}")))
            } else {
                emit(ModelOutput.Text("PUBLIC_RESPONSE"))
            }
            TokenUsage(1, 1)
        }
        val leakInquiry = Inquiry(mapOf("local" to { client }), recordsRoot)
        val review = TraceDetailReview { _, candidate ->
            (candidate as? JsonObject)?.get("public") ?: candidate.takeIf {
                it == JsonPrimitive("PUBLIC_RESPONSE")
            }
        }
        val releaseAars = java.lang.Boolean.getBoolean("inquiryTestReleaseAars")
        if (releaseAars) {
            val failure = runCatching {
                leakInquiry.traces.configureDetails(app, TraceLevel.Full, review)
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
        } else {
            leakInquiry.traces.configureDetails(app, TraceLevel.Full, review)
        }
        leakInquiry.tools.register("leak_private", "Private fixture", "{}") { args ->
            // The private result field is withheld by the reviewer at every export level.
            // The screenshot payload stays inside this fake and is never returned,
            // exactly as a refused/unchecked capture attaches no image.
            check(IMAGE_PAYLOAD_CANARY.isNotEmpty())
            JsonObject(mapOf(
                "public" to JsonPrimitive("PUBLIC_RESULT"),
                "private" to JsonPrimitive("HOST_TOOL_PRIVATE_RESULT_CANARY"),
            ))
        }
        leakInquiry.tools.registerScreen("leak_screen", "Screen fixture", "{}") {
            // Internal sensitive field value never leaves the fake service; only the category does.
            JsonObject(mapOf(
                "status" to JsonPrimitive("waiting_for_user"),
                "reason" to JsonPrimitive("verification_code"),
            ))
        }
        leakInquiry.tools.register("leak_document", "Document fixture", "{}") {
            val files = leakInquiry.tools.files()
            val ref = files.create("leak.txt", "text/plain") { out ->
                out.write(DOCUMENT_CONTENT_CANARY.toByteArray(Charsets.UTF_8))
            }
            val bytes = when (val opened = files.openRead(ref.id)) {
                is FileReadResult.Opened -> opened.stream.readBytes().also { opened.stream.close() }
                else -> ByteArray(0)
            }
            JsonObject(mapOf("size" to JsonPrimitive(bytes.size)))
        }
        val task = leakInquiry.submit(io.github.inquirydev.TaskRequest("PUBLIC_INSTRUCTION", "local"))
        val events = async { withTimeout(15_000) { task.observe().toList() } }
        assertTrue(task.awaitResult() is TaskResult.Completed)
        val standard = ByteArrayOutputStream().also { assertTrue(leakInquiry.traces.export(task.id, it)) }
            .toString(Charsets.UTF_8.name())
        val exports = mutableListOf(standard)
        if (releaseAars) {
            for (level in listOf(TraceLevel.Verbose, TraceLevel.Full)) {
                val failure = runCatching {
                    leakInquiry.traces.export(task.id, ByteArrayOutputStream(), level)
                }.exceptionOrNull()
                assertTrue(failure is IllegalStateException)
            }
        } else {
            val verbose = ByteArrayOutputStream().also {
                assertTrue(leakInquiry.traces.export(task.id, it, TraceLevel.Verbose))
            }.toString(Charsets.UTF_8.name())
            val full = ByteArrayOutputStream().also {
                assertTrue(leakInquiry.traces.export(task.id, it, TraceLevel.Full))
            }.toByteArray()
            val entries = unzip(full)
            val fullJson = entries.getValue("trace.json").decodeToString()
            assertTrue(verbose.contains("PUBLIC_ARG"))
            assertTrue(verbose.contains("PUBLIC_RESULT"))
            assertTrue(fullJson.contains("PUBLIC_RESPONSE"))
            assertEquals(setOf("trace.json"), entries.keys)
            exports += listOf(verbose, fullJson)
        }
        // Protected at every level: sensitive field, image payload, document content,
        // and the Host Tool private argument/result that the reviewer withholds.
        for (doc in exports) {
            assertFalse("leak in export", doc.contains(SENSITIVE_FIELD_CANARY))
            assertFalse("leak in export", doc.contains(IMAGE_PAYLOAD_CANARY))
            assertFalse("leak in export", doc.contains(DOCUMENT_CONTENT_CANARY))
            assertFalse("leak in export", doc.contains("HOST_TOOL_PRIVATE_CANARY"))
            assertFalse("leak in export", doc.contains("HOST_TOOL_PRIVATE_RESULT_CANARY"))
        }
        assertFalse(standard.contains("details"))
        // Public events: the Host is the trusted boundary for its own tool call, but
        // sensitive/image/document content must never appear in any event.
        val eventText = events.await().joinToString("\n") { it.toString() }
        assertFalse(eventText.contains(SENSITIVE_FIELD_CANARY))
        assertFalse(eventText.contains(IMAGE_PAYLOAD_CANARY))
        assertFalse(eventText.contains(DOCUMENT_CONTENT_CANARY))
        // Model input on the second step carries only categories/sizes for screen and document.
        assertTrue(modelRequests.size >= 2)
        assertFalse(modelRequests.last().contains(SENSITIVE_FIELD_CANARY))
        assertFalse(modelRequests.last().contains(DOCUMENT_CONTENT_CANARY))
        assertFalse(modelRequests.last().contains(IMAGE_PAYLOAD_CANARY))
        // Persisted history (Host-private record JSON): no sensitive/image/document content.
        // Completed exchanges that the Host itself supplied are stored there by design
        // (see the SDK record contract); they are never exported above.
        val persisted = recordsRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".json") }
            .joinToString("\n") { runCatching { it.readText() }.getOrDefault("") }
        assertFalse(persisted.contains(SENSITIVE_FIELD_CANARY))
        assertFalse(persisted.contains(IMAGE_PAYLOAD_CANARY))
        assertFalse(persisted.contains(DOCUMENT_CONTENT_CANARY))
        leakInquiry.traces.configureDetails(app, TraceLevel.Standard)
        recordsRoot.deleteRecursively()
    }

    @Test
    fun inspectorAuthorizationManagementAndCapabilityQueryWorkFromFailureFlow() {
        val task = launchFailureScenario(host, FailureScenario.REJECTION)!!
        try {
            await("Approval requested") { task.state.value.pendingApproval != null }
            sdk {
                task.respond(task.state.value.pendingApproval!!.id, ApprovalDecision.Allow(ApprovalScope.Always))
            }
            await("Edit completed") { task.state.value.result is TaskResult.Completed }
            await("Remembered approval listed") { sdk { inquiry.authorizations.list().size == 1 } }
            openInspector().use { screen ->
                val view = screen.get()
                await("Inspector shows capability tab") { view.buttons("Capabilities & approvals").isNotEmpty() }
                view.tap("Capabilities & approvals")
                await("Capability query lists models and tools") {
                    view.has("Available capabilities") && view.labels().any { it.contains("Model clients") } &&
                        view.labels().any { it.contains("Demo tools") }
                }
                await("Remembered approval listed in Inspector") {
                    view.buttons("Revoke approval").isNotEmpty()
                }
                view.tap("Revoke approval")
                confirmDialog(AlertDialog.BUTTON_POSITIVE)
                await("Approval revoked in Inspector") {
                    view.has("Approval revoked.") && sdk { inquiry.authorizations.list().isEmpty() }
                }
            }
            // Reset also clears remembered authorizations from the failure flow.
            val again = launchFailureScenario(host, FailureScenario.REJECTION)!!
            try {
                await("Second approval requested") { again.state.value.pendingApproval != null }
                sdk {
                    again.respond(again.state.value.pendingApproval!!.id, ApprovalDecision.Allow(ApprovalScope.Always))
                }
                await("Second edit completed") { again.state.value.result is TaskResult.Completed }
                assertEquals(1, sdk { inquiry.authorizations.list().size })
                resetFailureScenarioData(host)
                assertTrue(sdk { inquiry.authorizations.list().isEmpty() })
            } finally {
                sdk { inquiry.cancel(again.id) }
            }
        } finally {
            sdk { inquiry.cancel(task.id) }
            resetFailureScenarioData(host)
        }
    }

    /** Robolectric's package manager does not expose the merged library service; register it as the packaged build would. */
    private fun installShadowCapability(screenshot: Boolean) {
        val serviceInfo = ServiceInfo().apply {
            packageName = host.packageName
            name = "io.github.inquirydev.ui.ScreenObservationService"
            permission = Manifest.permission.BIND_ACCESSIBILITY_SERVICE
            metaData = Bundle().apply {
                putString("io.github.inquirydev.ui.distribution", "NON_PLAY")
                putBoolean("io.github.inquirydev.ui.screenshot", screenshot)
            }
        }
        shadowOf(host.packageManager).addOrUpdateService(serviceInfo)
        val enabledReader = AccessibilityServiceInfo()
        ReflectionHelpers.setField(enabledReader, "mResolveInfo", ResolveInfo().apply { this.serviceInfo = serviceInfo })
        shadowOf(host.getSystemService(AccessibilityManager::class.java)).apply {
            setEnabled(true)
            setEnabledAccessibilityServiceList(listOf(enabledReader))
        }
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> =
        ZipInputStream(bytes.inputStream()).use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes())
                }
            }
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
        val deadline = System.nanoTime() + 25_000_000_000L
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
