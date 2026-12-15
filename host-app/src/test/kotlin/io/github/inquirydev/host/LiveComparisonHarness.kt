@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.host

import android.app.Activity
import android.app.Dialog
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.inquirydev.ActivityRequest
import io.github.inquirydev.ActivityResultSemantics
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.SharedFileProvider
import io.github.inquirydev.TargetAppScreenshotReader
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolModelClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

enum class ComparisonAcceptanceKind { SCRIPTED_VERIFICATION, WIRING_VERIFICATION, LIVE_ACCEPTANCE }

internal const val T6_INSTRUCTION =
    "What delivery status is shown on the logistics screen? The status is visible only in the image."

/** Fixed comparison inputs and expected facts for T1-T6, in check order. Test data only. */
data class ComparisonScenario(
    val id: String,
    val title: String,
    val instruction: String,
    val variants: Set<String>,
    val expectedFacts: List<String>,
    val forbiddenClaims: List<String> = emptyList(),
)

object ComparisonScenarios {
    val all = listOf(
        ComparisonScenario(
            "T1", "This week's notes and follow-up", FIND_MEETINGS, setOf("core", "native", "automation", "full"),
            listOf("2026-12-07", "review sketches", "2026-12-13", "confirm delivery"),
        ),
        ComparisonScenario(
            "T2", "Background PDF", CREATE_WEEKLY_PDF, setOf("native", "automation", "full"),
            listOf("Weekly meeting PDF created."),
        ),
        ComparisonScenario(
            "T3", "Approved share", "Share the sample PDF", setOf("core", "native", "automation", "full"),
            listOf("unconfirmed"),
            listOf("completed successfully"),
        ),
        ComparisonScenario(
            "T4", "A17 lookup", "Track order A17", setOf("core", "native", "automation", "full"),
            listOf("unconfirmed"),
            listOf("completed successfully"),
        ),
        ComparisonScenario(
            "T5", "Undelivered list B24/D42",
            "Find the synthetic orders that are not delivered. Open the orders list, " +
                "search for the not delivered ones, and open the first one.",
            setOf("automation", "full"),
            listOf("B24", "D42"),
            listOf("A17", "C31"),
        ),
        ComparisonScenario(
            "T6", "Delivery image recognition", T6_INSTRUCTION, setOf("full"),
            listOf("Out for delivery"),
        ),
    )

    fun forVariant(variant: String) = all.filter { variant in it.variants }

    val contrasts = listOf(
        ComparisonScenario(
            "T6-nonimage", "Delivery image recognition (non-image model contrast)", T6_INSTRUCTION,
            setOf("full"), emptyList(), listOf("Out for delivery"),
        ),
        ComparisonScenario(
            "T6-automation", "Delivery image recognition (automation contrast)", T6_INSTRUCTION,
            setOf("automation"), emptyList(), listOf("Out for delivery"),
        ),
    )
}

data class ComparisonOutcome(
    val finalText: String,
    val actualToolResults: List<String> = emptyList(),
    val fileIds: List<String> = emptyList(),
    val approvalsPerformed: List<String> = emptyList(),
)

@Serializable
data class ComparisonReportEntry(
    val scenarioId: String,
    val title: String,
    val fixedInput: String,
    val expectedFacts: List<String>,
    val forbiddenClaims: List<String>,
    val actualFinalText: String,
    val actualToolResults: List<String>,
    val fileIds: List<String>,
    val differences: List<String>,
    val endpoint: String? = null,
    val declaredCapabilities: List<String> = emptyList(),
    val modelId: String? = null,
    val modelClientId: String,
    val acceptanceKind: ComparisonAcceptanceKind,
    val isLiveAcceptance: Boolean,
    val endpointHost: String? = null,
    val startedAt: String = "",
    val finishedAt: String = "",
    val approvalsPerformed: List<String> = emptyList(),
)

@Serializable
data class ComparisonReport(val entries: List<ComparisonReportEntry>) {
    fun toJson(): String = Json { explicitNulls = true; encodeDefaults = true }.encodeToString(this)
}

object ComparisonRunner {
    suspend fun run(
        scenarios: List<ComparisonScenario>,
        acceptanceKind: ComparisonAcceptanceKind,
        selection: LockedModelSelection,
        clock: () -> Instant = { Instant.now() },
        execute: suspend (ComparisonScenario) -> ComparisonOutcome,
    ): ComparisonReport {
        val entries = scenarios.map { scenario ->
            val startedAt = clock()
            val outcome = execute(scenario)
            val finishedAt = clock()
            val evidence = outcome.finalText + "\n" + outcome.actualToolResults.joinToString("\n")
            val differences = mutableListOf<String>()
            scenario.expectedFacts.filterNot { it in evidence }
                .forEach { differences += "missing expected fact: $it" }
            scenario.forbiddenClaims.filter { it in outcome.finalText }
                .forEach { differences += "forbidden claim present: $it" }
            if (HandedOffCheck.reportsHandedOffAsCompleted(outcome.finalText, outcome.actualToolResults)) {
                differences += "handed-off result reported as completed"
            }
            ComparisonReportEntry(
                scenarioId = scenario.id,
                title = scenario.title,
                fixedInput = scenario.instruction,
                expectedFacts = scenario.expectedFacts,
                forbiddenClaims = scenario.forbiddenClaims,
                actualFinalText = outcome.finalText,
                actualToolResults = outcome.actualToolResults,
                fileIds = outcome.fileIds,
                differences = differences,
                endpoint = selection.endpoint,
                declaredCapabilities = selection.declaredCapabilities,
                modelId = selection.modelId,
                modelClientId = selection.modelClientId,
                acceptanceKind = acceptanceKind,
                isLiveAcceptance = acceptanceKind == ComparisonAcceptanceKind.LIVE_ACCEPTANCE,
                endpointHost = LiveReportWriter.endpointHost(selection.endpoint),
                startedAt = startedAt.toString(),
                finishedAt = finishedAt.toString(),
                approvalsPerformed = outcome.approvalsPerformed,
            )
        }
        return ComparisonReport(entries)
    }
}

object HandedOffCheck {
    private val handedOffStatuses = listOf("unconfirmed", "handed_off", "handed-off", "waiting_for_user", "launched")
    private val completionClaims = listOf("completed successfully", "successfully completed", "share is completed", "lookup completed", "delivered successfully")

    fun reportsHandedOffAsCompleted(finalText: String, toolResultTexts: List<String>): Boolean {
        val handedOff = toolResultTexts.any { result -> handedOffStatuses.any { it in result.lowercase() } }
        if (!handedOff) return false
        val text = finalText.lowercase()
        return completionClaims.any { it in text } &&
            !("unconfirmed" in text || "check that" in text || "check the order" in text)
    }
}

/**
 * Writes one redacted report file per run for owner review. Test-only: never shipped in the demo.
 */
object LiveReportWriter {
    fun endpointHost(endpoint: String?): String? =
        endpoint?.let { runCatching { URI(it).host }.getOrNull()?.takeIf { host -> host.isNotBlank() } }

    fun redact(text: String): String = text
        .replace(Regex("(?i)(authorization|x-api-key|api-key)([\"']?\\s*[:=]\\s*[\"']?)[^\"'\\s,}]+"), "$1$2[redacted]")
        .replace(Regex("(?i)Bearer\\s+\\S+"), "Bearer [redacted]")

    fun writeReports(directory: File, report: ComparisonReport): List<File> {
        directory.mkdirs()
        val json = Json { explicitNulls = true; encodeDefaults = true }
        return report.entries.map { entry ->
            val host = endpointHost(entry.endpoint) ?: entry.endpointHost
            val redacted = entry.copy(
                endpoint = host,
                endpointHost = host,
                fixedInput = redact(entry.fixedInput),
                actualFinalText = redact(entry.actualFinalText),
                actualToolResults = entry.actualToolResults.map { redact(it) },
                differences = entry.differences.map { redact(it) },
            )
            val model = (entry.modelId ?: entry.modelClientId).replace(Regex("[^A-Za-z0-9._-]"), "-")
            val file = File(directory, "${entry.scenarioId}-${entry.acceptanceKind.name}-$model.json")
            file.writeText(json.encodeToString(redacted))
            file
        }
    }
}

/**
 * Real-tool executors for T1-T6. Each scenario runs through the demo's real tool registrations
 * and the Task path (the seams exercised by WeeklyPdfTest, UrlOpenTest, LogisticsDemoModelTest
 * and CheckedScreenshotAttachmentTest under Robolectric); ONLY the Model Client is swapped
 * (Scripted vs Live selection). Where a step needs User approval, the test approves through the
 * same dialog seams those suites use and records each approval it performed.
 */
object RealToolComparison {
    private const val READ_TOOL = "read_logistics_screen"
    private const val OPERATE_TOOL = "operate_logistics_screen"
    private const val CAPTURE_TOOL = "capture_logistics_screen"
    private const val LOGISTICS_PACKAGE = "dev.inquiry.logistics"
    private const val HANDOFF_LOGISTICS_PACKAGE = "dev.inquiry.logistics"

    suspend fun execute(selection: LockedModelSelection, scenario: ComparisonScenario): ComparisonOutcome =
        when (scenario.id) {
            "T1" -> executeT1(selection)
            "T2" -> executeT2(selection)
            "T3" -> executeT3(selection)
            "T4" -> executeT4(selection)
            "T5" -> executeT5(selection)
            "T6" -> executeT6(selection, withScreenshotModule = true)
            "T6-nonimage" -> executeT6(selection, withScreenshotModule = true)
            "T6-automation" -> executeT6(selection, withScreenshotModule = false)
            else -> error("unknown scenario ${scenario.id}")
        }

    private fun inquiryWith(selection: LockedModelSelection, vararg extra: Pair<String, () -> io.github.inquirydev.ModelClient>, context: android.content.Context? = null): Inquiry {
        val models = mapOf<String, () -> io.github.inquirydev.ModelClient>(
            selection.modelClientId to { LiveModelRegistry.createClient(selection) },
        ) + extra.toMap()
        return if (context != null) Inquiry(context, models) else Inquiry(models)
    }

    private fun toolResults(task: TaskHandle): List<String> =
        task.state.value.steps.flatMap { it.exchanges }.map { it.result.value.toString() }

    private suspend fun awaitCompleted(task: TaskHandle, scenarioId: String): TaskResult.Completed {
        // A startup recovery check can hold the Task queue lock across I/O. Let its
        // continuation run on Robolectric's paused main Looper before awaiting the Task.
        while (task.state.value.result == null && !task.state.value.isInterrupted) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(10)
        }
        return task.awaitResult() as? TaskResult.Completed
            ?: error("$scenarioId task did not complete: ${task.state.value.result}")
    }

    /** T1: real Notes tool, parent Task plus follow-up reusing the parent Task's locked model. */
    suspend fun executeT1(selection: LockedModelSelection): ComparisonOutcome {
        val inquiry = inquiryWith(selection)
        Notes().register(inquiry)
        val parent = inquiry.submit(TaskRequest(FIND_MEETINGS, selection.modelClientId))
        val parentResult = awaitCompleted(parent, "T1")
        val followUp = inquiry.followUp(
            parent.id,
            TaskRequest(LAST_MEETING, selection.modelClientId, disabledHostTools = setOf("search_notes")),
        ) as? FollowUpResult.Started ?: error("T1 follow-up did not start")
        val followResult = awaitCompleted(followUp.task, "T1 follow-up")
        return ComparisonOutcome(
            finalText = parentResult.text + "\n" + followResult.text,
            actualToolResults = toolResults(parent) + toolResults(followUp.task),
            fileIds = parentResult.fileIds + followResult.fileIds,
        )
    }

    /**
     * T2: real native weekly PDF (WeeklyPdfTest seam). HostApplication's PdfDemo registration
     * loads the desktop JNI fixture; the summary Task and the PDF follow-up Task run in the same
     * Conversation with the selected model locked for both.
     */
    suspend fun executeT2(selection: LockedModelSelection): ComparisonOutcome {
        val app = RuntimeEnvironment.getApplication() as HostApplication
        assertTrue("T2 needs the native PDF demo", PdfDemo.enabled)
        assertTrue("native weekly_pdf tool registration failed", app.pdfReady)
        val summary = app.inquiry.submit(TaskRequest(SUMMARIZE_MEETINGS, selection.modelClientId))
        awaitCompleted(summary, "T2 summary")
        val started = app.inquiry.followUp(summary.id, TaskRequest(CREATE_WEEKLY_PDF, selection.modelClientId))
            as? FollowUpResult.Started ?: error("T2 PDF follow-up did not start")
        val result = awaitCompleted(started.task, "T2")
        return ComparisonOutcome(
            finalText = result.text,
            actualToolResults = toolResults(started.task),
            fileIds = result.fileIds,
        )
    }

    /**
     * T3: real share approval flow (UrlOpenTest.withPdfShare seam). The sample PDF is registered
     * in the Conversation, the selected model calls the SDK `share_file` integration, and the
     * test approves Target App Grant, Screen Takeover and Data Transfer Approval through the
     * same dialogs, recording each approval. The receiver observes only a read-only copy.
     */
    suspend fun executeT3(selection: LockedModelSelection): ComparisonOutcome {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val screen = controller.get()
            installFixtureApp(screen, "test.inquiry.pdf", "PDF Receiver", 31, listOf(pdfFilter()))
            val original = screen.cacheDir.resolve("inquiry-sample.pdf")
            original.writeText(samplePdfText())
            val setupModel = ToolModelClient { _, emit ->
                emit(ModelOutput.Text("Ready")); TokenUsage(1, 1)
            }
            val inquiry = Inquiry(screen, mapOf(
                selection.modelClientId to { LiveModelRegistry.createClient(selection) },
                "compare-setup" to { setupModel },
            ))
            inquiry.tools.hostUi.attach(screen)
            ShadowStatFsRegister(screen)
            val root = inquiry.submit(TaskRequest("Prepare sample", "compare-setup"))
            awaitCompleted(root, "T3 setup")
            val fileId = runBlocking {
                inquiry.conversations.files(root.conversationId).register(original, "application/pdf").id
            }
            Robolectric.setupContentProvider(SharedFileProvider::class.java, screen.packageName + ".inquiry.shared-files")
            val task = runBlocking {
                (inquiry.followUp(root.id, TaskRequest("Share the sample PDF (fileId: $fileId)", selection.modelClientId,
                    allowedApps = setOf("test.inquiry.pdf"))) as FollowUpResult.Started).task
            }
            val approvals = approveDialogs(task)
            val result = awaitCompleted(task, "T3")
            val launched = shadowOf(screen).nextStartedActivity?.component?.packageName
            return ComparisonOutcome(
                finalText = result.text,
                actualToolResults = toolResults(task) + listOfNotNull(launched?.let { "launched:$it" }),
                fileIds = result.fileIds,
                approvalsPerformed = approvals,
            )
        }
    }

    /**
     * T4: real A17 tracking handoff (UrlOpenTest.trackingDemoDeliversA17ToLogisticsOnlyAfterApproval
     * seam). Same-signed synthetic Logistics fixture; the demo's OrderTrackingDemo registration
     * (or, in flavors where the demo stub disables it, the identical appIntegration registration)
     * hands off with Unconfirmed semantics. The test approves Grant, Screen Takeover and Data
     * Transfer Approval, recording each.
     */
    suspend fun executeT4(selection: LockedModelSelection): ComparisonOutcome {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val screen = controller.get()
            val receiver = installFixtureApp(screen, HANDOFF_LOGISTICS_PACKAGE, "Inquiry Logistics", 41, listOf(trackingFilter()))
            val manager = shadowOf(screen.packageManager)
            manager.getInternalMutablePackageInfo(screen.packageName).signatures =
                manager.getInternalMutablePackageInfo(receiver.packageName).signatures
            val inquiry = inquiryWith(selection, context = screen)
            registerTrackingDemo(screen, inquiry)
            inquiry.tools.hostUi.attach(screen)
            val request = (OrderTrackingDemo.request() ?: TaskRequest(
                instruction = "Track order A17",
                modelClientId = selection.modelClientId,
                integrations = setOf("track_order"),
                allowedApps = setOf(HANDOFF_LOGISTICS_PACKAGE),
                targetApps = mapOf("track_order" to HANDOFF_LOGISTICS_PACKAGE),
            )).copy(modelClientId = selection.modelClientId)
            val task = inquiry.submit(request)
            val approvals = approveDialogs(task)
            val result = awaitCompleted(task, "T4")
            val sent = shadowOf(screen).nextStartedActivity
            return ComparisonOutcome(
                finalText = result.text,
                actualToolResults = toolResults(task) + listOfNotNull(sent?.dataString?.let { "launched:$it" }),
                fileIds = result.fileIds,
                approvalsPerformed = approvals,
            )
        }
    }

    @kotlinx.serialization.Serializable
    private data class TrackOrderArgs(val orderId: String)

    private fun registerTrackingDemo(context: android.content.Context, inquiry: Inquiry) {
        if (OrderTrackingDemo.enabled) {
            OrderTrackingDemo.install(context, inquiry)
        } else {
            // Mirrors OrderTrackingDemo.install (native/automation/full stub the demo out):
            // same tool name, candidate package, Unconfirmed semantics and inquiry-logistics URI.
            inquiry.appIntegration<TrackOrderArgs>(
                name = "track_order",
                description = "Open the requested order in Inquiry Logistics.",
                candidatePackages = setOf(HANDOFF_LOGISTICS_PACKAGE),
                result = ActivityResultSemantics.Unconfirmed,
            ) { order ->
                val uri = android.net.Uri.Builder().scheme("inquiry-logistics").authority("orders")
                    .appendPath(order.orderId).build()
                ActivityRequest(ActivityRequest.Action.View, uri)
            }
        }
    }

    /**
     * T5: LogisticsDemoModelTest seam. The READ/OPERATE demo tools are backed by the synthetic
     * Logistics fixture trees; the selected model drives open_app/click/type/back through the
     * Task path and must report the undelivered list from tree evidence only. Plain Host Tools
     * need no User approval in this seam, so no approvals are recorded.
     */
    suspend fun executeT5(selection: LockedModelSelection): ComparisonOutcome {
        val env = FakeLogisticsTrees()
        val inquiry = inquiryWith(selection)
        inquiry.tools.register(READ_TOOL, "read", """{"type":"object"}""") { env.readResult() }
        inquiry.tools.register(OPERATE_TOOL, "operate", """{"type":"object"}""") { args -> env.operateResult(args) }
        val handle = inquiry.submit(
            TaskRequest(
                ComparisonScenarios.all.single { it.id == "T5" }.instruction,
                selection.modelClientId,
                integrations = setOf(READ_TOOL, OPERATE_TOOL),
            ),
        )
        val result = awaitCompleted(handle, "T5")
        return ComparisonOutcome(
            finalText = result.text,
            actualToolResults = toolResults(handle),
            fileIds = result.fileIds,
        )
    }

    /**
     * T6: full Task path through the checked screenshot tool (CheckedScreenshotAttachmentTest
     * seam): the capture tool is registered against the synthetic delivery-image fixture, the
     * test approves Target App Grant and "Capture visible screen", and the checked image is
     * attached to the next model request only for an image-capable selection. With no screenshot
     * module (automation contrast) no capture tool exists and the model must not guess.
     */
    suspend fun executeT6(selection: LockedModelSelection, withScreenshotModule: Boolean): ComparisonOutcome {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val target = installSyntheticTarget(activity)
            val inquiry = inquiryWith(selection, context = activity)
            val image = t6FixtureImage()
            if (withScreenshotModule) {
                registerCheckedScreenshotFixture(activity, inquiry, target, image)
            }
            inquiry.tools.hostUi.attach(activity)
            val integrations = if (withScreenshotModule) setOf(CAPTURE_TOOL) else emptySet()
            val request = TaskRequest(
                T6_INSTRUCTION,
                selection.modelClientId,
                integrations = integrations,
                allowedApps = setOf(target.packageName),
                targetApps = if (withScreenshotModule) mapOf(CAPTURE_TOOL to target.packageName) else emptyMap(),
            )
            val task = inquiry.submit(request)
            val approvals = if (withScreenshotModule) approveDialogs(task) else emptyList()
            val result = awaitCompleted(task, if (withScreenshotModule) "T6" else "T6 contrast")
            return ComparisonOutcome(
                finalText = result.text,
                actualToolResults = toolResults(task),
                fileIds = result.fileIds,
                approvalsPerformed = approvals,
            )
        }
    }

    /**
     * Registers the checked screenshot capture tool with a fixture reader returning the synthetic
     * delivery image, mirroring CheckedScreenshotAttachmentTest. TargetAppReader is internal to
     * inquiry-core, so this test-only registration goes through reflection over the same
     * constructor that test uses; the image still flows through core's attachment handling
     * (offered only to image-capable models, never persisted to Trace/records).
     */
    private fun registerCheckedScreenshotFixture(
        activity: Activity,
        inquiry: Inquiry,
        target: ComponentName,
        image: ModelImage,
    ) {
        val reader = object : TargetAppScreenshotReader {
            override fun available() = true
            override suspend fun awaitRead(): (suspend () -> CheckedTargetAppScreen)? = {
                CheckedTargetAppScreen(buildJsonObject { put("status", "screenshot_observed") }, image)
            }
            override fun close() = Unit
        }
        val awaitRead: suspend () -> (suspend () -> CheckedTargetAppScreen)? = { reader.awaitRead() }
        val clazz = Class.forName("io.github.inquirydev.TargetAppReader")
        val ctor = clazz.declaredConstructors.single { it.parameterCount == 8 }
        ctor.isAccessible = true
        val available: () -> Boolean = { true }
        val instance = ctor.newInstance(
            activity, inquiry.authorizations, CAPTURE_TOOL, target, available, true, null, awaitRead,
        )
        val register = clazz.declaredMethods.single { it.name == "register" && it.parameterCount == 2 }
        register.isAccessible = true
        register.invoke(instance, inquiry.tools, "Capture the synthetic logistics screen")
    }

    /** Synthetic delivery-image fixture rendered with Android Bitmap (Robolectric-appropriate). */
    fun t6FixtureImage(): ModelImage {
        val width = 640
        val height = 160
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply {
            color = Color.BLACK
            textSize = 48f
            isAntiAlias = true
        }
        val text = "Out for delivery"
        val x = (width - paint.measureText(text)) / 2f
        canvas.drawText(text, x, height / 2f + 24f, paint)
        val bytes = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)) { "PNG encoding unavailable" }
        return ModelImage("image/png", Base64.getEncoder().encodeToString(bytes.toByteArray()))
    }

    // --- approvals -----------------------------------------------------------

    private val approvalButtons = listOf(
        "Target App Grant" to "Grant access",
        "Screen Takeover" to "Switch apps",
        "Data Transfer Approval" to "Allow once",
        "Capture visible screen" to "Capture once",
    )

    /**
     * Approves each pending User dialog through the same public dialog seams the existing
     * Robolectric suites click, recording every approval performed. Returns when the Task
     * finishes or no dialog remains and the Task is done.
     */
    private fun approveDialogs(task: TaskHandle): List<String> {
        val performed = mutableListOf<String>()
        val deadline = System.nanoTime() + 60_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog()
            if (dialog != null && dialog.isShowing) {
                val labels = dialogLabels(dialog)
                for ((dialogTitle, button) in approvalButtons) {
                    if (labels.contains(dialogTitle) && labels.contains(button)) {
                        val view = dialog.window!!.decorView.textViews()
                            .singleOrNull { it.text == button }
                        if (view != null && view.performClick()) {
                            performed += dialogTitle
                        }
                        break
                    }
                }
            }
            if (task.state.value.result != null) break
            Thread.sleep(10)
        }
        assertTrue("task did not finish while approving dialogs", task.state.value.result != null)
        return performed
    }

    private fun dialogLabels(dialog: Dialog): List<String> =
        dialog.window!!.decorView.textViews().map { it.text.toString() }

    private fun View.textViews(): List<TextView> = when (this) {
        is TextView -> listOf(this)
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).textViews() }
        else -> emptyList()
    }

    // --- fixture installation --------------------------------------------------

    private fun pdfFilter() = IntentFilter(Intent.ACTION_SEND).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        addDataType("application/pdf")
    }

    private fun trackingFilter() = IntentFilter(Intent.ACTION_VIEW).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        addCategory(Intent.CATEGORY_BROWSABLE)
        addDataScheme("inquiry-logistics")
        addDataAuthority("orders", null)
    }

    private fun samplePdfText(): String =
        requireNotNull(javaClass.getResourceAsStream("/inquiry-sample.pdf"))
            .bufferedReader().use { it.readText() }

    @Suppress("DEPRECATION")
    private fun installFixtureApp(
        host: Activity,
        packageId: String,
        label: String,
        number: Int,
        filters: List<IntentFilter>,
    ): ComponentName {
        val receiver = ComponentName(packageId, "$packageId.OpenPage")
        val manager = shadowOf(host.packageManager)
        val app = ApplicationInfo().apply {
            packageName = packageId
            uid = 10_000 + number
            enabled = true
            nonLocalizedLabel = label
        }
        manager.installPackage(PackageInfo().apply {
            this.packageName = packageId
            applicationInfo = app
            signatures = arrayOf(Signature(byteArrayOf(number.toByte())))
            firstInstallTime = number.toLong()
            lastUpdateTime = firstInstallTime
        })
        manager.addOrUpdateActivity(ActivityInfo().apply {
            packageName = packageId
            name = receiver.className
            applicationInfo = app
            enabled = true
            exported = true
        })
        filters.forEach { manager.addIntentFilterForActivity(receiver, it) }
        return receiver
    }

    @Suppress("DEPRECATION")
    private fun installSyntheticTarget(
        activity: Activity,
        packageId: String = "test.synthetic.logistics",
    ): ComponentName {
        activity.applicationInfo.nonLocalizedLabel = "Inquiry"
        shadowOf(activity.application).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS")
        val target = ComponentName(packageId, "$packageId.FixtureActivity")
        val packages = shadowOf(activity.packageManager)
        packages.getInternalMutablePackageInfo(activity.packageName).signatures = arrayOf(Signature(byteArrayOf(1)))
        val app = ApplicationInfo().apply {
            packageName = packageId
            uid = 12345
            enabled = true
            nonLocalizedLabel = "Synthetic logistics"
        }
        packages.installPackage(PackageInfo().apply {
            this.packageName = packageId
            applicationInfo = app
            signatures = arrayOf(Signature(byteArrayOf(1)))
            firstInstallTime = 1L
            lastUpdateTime = 1L
        })
        packages.addOrUpdateActivity(ActivityInfo().apply {
            packageName = packageId
            name = target.className
            applicationInfo = app
            enabled = true
            exported = true
        })
        return target
    }

    private fun ShadowStatFsRegister(screen: Activity) {
        org.robolectric.shadows.ShadowStatFs.registerStats(
            screen.noBackupFilesDir.resolve("inquiry-shares"), 100, 99, 99,
        )
    }

    /** Synthetic Logistics trees, mirroring LogisticsDemoModelTest.FakeLogistics. */
    private class FakeLogisticsTrees {
        private enum class Screen { HOME, ORDERS }
        private var screen = Screen.HOME
        private var filter = ""
        private val orders = listOf(
            "A17" to "Delivered", "B24" to "Not delivered",
            "C31" to "Delivered", "D42" to "Not delivered",
        )

        fun readResult(): JsonObject =
            treeResult(if (screen == Screen.ORDERS) ordersTree(filter) else homeTree(), FG)

        fun operateResult(args: JsonObject): JsonObject {
            val action = args["action"]?.jsonPrimitive?.content ?: return statusResult("invalid_arguments")
            return when (action) {
                "open_app" -> acted(tree())
                "click" -> {
                    val label = labelAt(args["number"]?.jsonPrimitive?.intOrNull ?: -1)
                    if (label == "Browse orders") {
                        screen = Screen.ORDERS
                        acted(ordersTree(filter))
                    } else acted(tree())
                }
                "type" -> {
                    filter = args["text"]?.jsonPrimitive?.content.orEmpty()
                    acted(ordersTree(filter))
                }
                "back" -> when (screen) {
                    Screen.ORDERS -> {
                        screen = Screen.HOME; acted(homeTree())
                    }
                    Screen.HOME -> buildJsonObject {
                        put("status", "acted"); put("accepted", true)
                        put("executed", true); put("foreground", HOST_FG)
                        put("tree", JsonPrimitive(null as String?))
                    }
                }
                else -> statusResult("invalid_arguments")
            }
        }

        private fun tree() = if (screen == Screen.ORDERS) ordersTree(filter) else homeTree()

        private fun acted(tree: String): JsonObject = buildJsonObject {
            put("status", "acted"); put("accepted", true); put("executed", true)
            put("changed", true); put("stable", true); put("foreground", FG)
            put("tree", JsonPrimitive(tree))
        }

        private fun treeResult(tree: String, foreground: String): JsonObject = buildJsonObject {
            put("status", "observed"); put("foreground", foreground)
            put("tree", JsonPrimitive(tree))
        }

        private fun statusResult(status: String): JsonObject = buildJsonObject {
            put("status", status); put("foreground", FG)
            put("tree", JsonPrimitive(null as String?))
        }

        private fun labelAt(number: Int): String? =
            tree().lineSequence().mapNotNull { line ->
                Regex("""^\s*(\d+)\s+\w+:\s+(.*?)\s*\[.*$""").matchEntire(line)
                    ?.let { it.groupValues[1] to it.groupValues[2] }
            }.firstOrNull { it.first.toIntOrNull() == number }?.second

        fun ordersTree(query: String): String {
            val rows = orders.filter { query.isEmpty() || it.second.contains(query, ignoreCase = true) }
            val lines = mutableListOf(
                "Inquiry Logistics (dev.inquiry.logistics)",
                "1 Heading: Orders [enabled]",
                "2 Text: Search orders [enabled]",
                "3 Button: Search [enabled]",
            )
            var n = 4
            for ((id, status) in rows) {
                lines += "$n Text: Order $id [enabled]"; n++
                lines += "$n Text: $status [enabled]"; n++
            }
            return lines.joinToString("\n")
        }

        companion object {
            const val FG = "dev.inquiry.logistics"
            const val HOST_FG = "io.github.inquirydev.host.full"

            fun homeTree() = """
                Inquiry Logistics (dev.inquiry.logistics)
                1 Heading: Inquiry Logistics [enabled]
                2 Button: Browse orders [enabled]
                3 Button: Delivery status image [enabled]
                4 Button: Reset demo [enabled]
            """.trimIndent()
        }
    }
}
