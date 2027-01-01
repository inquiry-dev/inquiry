package io.github.inquirydev.host

import android.content.Context
import io.github.inquirydev.FileReadResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelClient
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.PartialModelResponseException
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolFailure
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.UiOperationCapability
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val FAILURE_RETRY_MODEL = "scripted-failure-retry"
internal const val FAILURE_SCREENSHOT_MODEL = "scripted-failure-screenshot"
internal const val FAILURE_SENSITIVE_MODEL = "scripted-failure-sensitive"
internal const val FAILURE_DOCUMENT_INVALIDATION_MODEL = "scripted-failure-document-invalidation"

internal const val SENSITIVE_FIELD_CANARY = "SENSITIVE_FIELD_CANARY"
internal const val IMAGE_PAYLOAD_CANARY = "IMAGE_PAYLOAD_CANARY"
internal const val LATE_IMAGE_CANARY = "LATE_IMAGE_CANARY"
internal const val DOCUMENT_CONTENT_CANARY = "DOCUMENT_CONTENT_CANARY"

/**
 * Debug-only fake services behind the screenshot, sensitive-screen and
 * document-invalidation menu entries. The fakes hold protected canaries
 * internally and never return them: a screenshot that is refused, fails to
 * initialize, times out at eight seconds or arrives late carries no image,
 * a sensitive screen carries only its category, and a released document
 * carries only its size/status. No SDK module contains this seam.
 */
internal object FailureScenarioFakes {
    enum class ScreenshotMode { NONE, REFUSED, INITIALIZATION_FAILURE, TIMEOUT, LATE_RESULT }

    @Volatile var screenshotMode = ScreenshotMode.NONE
    val sensitiveCalls = AtomicInteger()
    val documentReads = AtomicInteger()
    val documentCreated = AtomicInteger()
    val modelRequests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile var lateCompleted = false

    fun reset() {
        screenshotMode = ScreenshotMode.NONE
        sensitiveCalls.set(0)
        documentReads.set(0)
        documentCreated.set(0)
        synchronized(modelRequests) { modelRequests.clear() }
        lateCompleted = false
    }
}

private suspend fun fakeScreenshot(): JsonObject {
    // Held internally only; checked failures never attach this payload.
    val imagePayload = IMAGE_PAYLOAD_CANARY
    check(imagePayload.isNotEmpty())
    return when (FailureScenarioFakes.screenshotMode) {
        FailureScenarioFakes.ScreenshotMode.INITIALIZATION_FAILURE ->
            throw ToolFailure("ocr_initialization_failed")
        FailureScenarioFakes.ScreenshotMode.TIMEOUT -> {
            withTimeoutOrNull(8_000) { delay(9_000) }
            throw ToolFailure("screenshot_timeout")
        }
        FailureScenarioFakes.ScreenshotMode.LATE_RESULT -> {
            val late = CompletableDeferred<String>()
            CoroutineScope(Dispatchers.Default).launch {
                delay(9_000)
                FailureScenarioFakes.lateCompleted = true
                late.complete(LATE_IMAGE_CANARY)
            }
            withTimeoutOrNull(8_000) { late.await() }
            throw ToolFailure("screenshot_timeout")
        }
        else -> throw ToolFailure("screenshot_not_installed")
    }
}

private fun fakeSensitiveScreen(): JsonObject {
    FailureScenarioFakes.sensitiveCalls.incrementAndGet()
    // The sensitive field value stays inside the fake service.
    check(SENSITIVE_FIELD_CANARY.isNotEmpty())
    return buildJsonObject {
        put("status", "waiting_for_user")
        put("reason", "verification_code")
    }
}

private suspend fun fakeDocument(inquiry: Inquiry): JsonObject {
    val files = inquiry.tools.files()
    val ref = files.create("scenario-document.txt", "text/plain") { out ->
        out.write(DOCUMENT_CONTENT_CANARY.toByteArray(Charsets.UTF_8))
    }
    FailureScenarioFakes.documentCreated.incrementAndGet()
    val opened = files.openRead(ref.id)
    if (opened is FileReadResult.Opened) {
        opened.stream.readBytes().also { opened.stream.close() }
        FailureScenarioFakes.documentReads.incrementAndGet()
    }
    files.release(ref.id)
    return buildJsonObject {
        put("status", "invalidated")
        put("fileId", ref.id)
    }
}

private fun failureScreenshotModel() = object : ToolModelClient {
    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        FailureScenarioFakes.modelRequests += request.toString()
        if (request.history.isEmpty()) {
            emit(ModelOutput.Call(ToolCall("shot-1", "scenario_screenshot", "{}")))
        } else {
            val result = request.history.last().result
            val text = if (result.error != null) "Screenshot unavailable: ${result.error}"
            else "Screenshot unavailable: ${result.value?.toString()}"
            emit(ModelOutput.Text(text))
        }
        return TokenUsage(1, 1)
    }
}

private fun failureSensitiveModel() = object : ToolModelClient {
    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        FailureScenarioFakes.modelRequests += request.toString()
        if (request.history.isEmpty()) {
            emit(ModelOutput.Call(ToolCall("sensitive-1", "scenario_sensitive_screen", "{}")))
        } else {
            val reason = request.history.last().result.value?.toString() ?: "unknown"
            emit(ModelOutput.Text("Sensitive screen handoff: $reason"))
        }
        return TokenUsage(1, 1)
    }
}

private fun failureDocumentInvalidationModel() = object : ToolModelClient {
    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        FailureScenarioFakes.modelRequests += request.toString()
        if (request.history.isEmpty()) {
            emit(ModelOutput.Call(ToolCall("doc-1", "scenario_document", "{}")))
        } else {
            val result = request.history.last().result
            val text = if (result.error != null) "Document could not be read: ${result.error}"
            else "Document invalidated after release."
            emit(ModelOutput.Text(text))
        }
        return TokenUsage(1, 1)
    }
}

/**
 * Debug-only developer menu entry point used by the demo Host. The release
 * stub has the same shape with no catalogue, labels, or models, so release
 * demo builds contain none of this code.
 */
internal object DeveloperMenu {
    fun menuTitle() = "Failure scenarios"
    fun resetTitle() = "Reset failure-scenario data"
    fun resetDoneText() = "Failure-scenario data reset"
    fun models(): Map<String, () -> ModelClient> = mapOf(
        FAILURE_RETRY_MODEL to ::failureRetryModel,
        FAILURE_SCREENSHOT_MODEL to ::failureScreenshotModel,
        FAILURE_SENSITIVE_MODEL to ::failureSensitiveModel,
        FAILURE_DOCUMENT_INVALIDATION_MODEL to ::failureDocumentInvalidationModel,
    )
    fun install(app: HostApplication) = installScenarioTools(app.inquiry)
    fun installScenarioTools(inquiry: Inquiry) {
        val registrations = listOf<() -> Unit>(
            { inquiry.tools.register("scenario_screenshot", "Request a checked screenshot (failure scenario).", """{"type":"object"}""") { fakeScreenshot() } },
            { inquiry.tools.registerScreen("scenario_sensitive_screen", "Read a screen (sensitive failure scenario).", """{"type":"object"}""") { fakeSensitiveScreen() } },
            { inquiry.tools.register("scenario_document", "Read a Conversation document (invalidation scenario).", """{"type":"object"}""") { fakeDocument(inquiry) } },
        )
        registrations.forEach { runCatching { it() } }
    }
    fun choices(context: Context): List<DeveloperScenarioChoice> =
        availableFailureScenarios(context).map { DeveloperScenarioChoice(it.title, it.guidance) }
    fun launch(app: HostApplication, title: String): TaskHandle? {
        val scenario = FailureScenario.entries.first { it.title == title }
        return launchFailureScenario(app, scenario)
    }
    fun reset(app: HostApplication) = resetFailureScenarioData(app)
}

private fun failureRetryModel() = object : ToolModelClient {
    private val attempts = AtomicInteger()

    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        if (attempts.incrementAndGet() == 1) {
            emit(ModelOutput.Text("partial "))
            throw PartialModelResponseException()
        }
        emit(ModelOutput.Text("Recovered after a partial response."))
        return TokenUsage(1, 4)
    }
}

/**
 * Developer failure scenarios for the demo Host App only.
 *
 * These scenarios reuse the public SDK seams (scripted Model Clients, the
 * connectivity flow, approvals and the recovery tool). No fault-injection
 * API is added to the shipped SDK modules, and a scenario whose capability
 * is not packaged in this Host build cannot be launched.
 */
internal enum class FailureScenario(val title: String, val guidance: String) {
    BACKGROUND_WAIT(
        "Background wait for an answer",
        "Switch away from Inquiry, then open the Task Inspector: the Task keeps waiting for an answer.",
    ),
    PROCESS_INTERRUPTION(
        "Process interruption (recovery counter)",
        "Watch the demo counter increment once, then force-stop the Host App and reopen it. " +
            "Reconnecting by ID in the Inspector does not re-run the tool; Resume reports the outcome as unknown.",
    ),
    CANCELLATION(
        "Cancel a running review",
        "Open the Task Inspector and cancel the running review.",
    ),
    REJECTION(
        "Reject a consequential approval",
        "Reject the note edit in the Host. The December 10 note must stay unchanged.",
    ),
    NETWORK_LOSS(
        "Network loss and restore",
        "The simulated connection is offline. Restore it from the offline review controls or reset the scenario data.",
    ),
    MODEL_RETRY(
        "Model retry after a partial response",
        "The scripted model breaks mid-response once; the Harness discards it and calls the model again. " +
            "Each call counts as a step, so the Trace shows attempt 2 under Step 2.",
    ),
    DOCUMENT_REPLACEMENT(
        "Document replacement before share approval",
        "Replace the sample PDF after registration and before approving the share. Denying the approval " +
            "hands off nothing; re-registering after a replacement reviews the current file.",
    ),
    NATIVE_PDF_INTERRUPTION(
        "Native PDF interruption",
        "Start the weekly PDF from a summary, switch away, then force-stop the Host App. " +
            "The Inspector distinguishes the interrupted call from a completed one.",
    ),
    SENSITIVE_HANDOFF(
        "Sensitive screen handoff after restart",
        "Simulates a protected screen. The Task waits for you and records only the screen category. " +
            "The restart check with a real protected screen needs the Logistics demo.",
    ),
    CHECKED_SCREENSHOT(
        "Checked screenshot limits",
        "Simulates a refused capture. No image is attached and the Trace Tool span fails. The other checked " +
            "screenshot entries cover initialization, the eight-second limit and late results.",
    ),
    DOCUMENT_INVALIDATION(
        "Document invalidation after release",
        "Create a Conversation document, read it once, then release its File ID. Later opens report unavailable " +
            "and the content is read only once.",
    ),
    SCREENSHOT_REFUSED(
        "Checked screenshot refused (no image)",
        "Request a checked screenshot while capture is refused. No image is attached; the Trace Tool span fails.",
    ),
    SCREENSHOT_INITIALIZATION_FAILURE(
        "Checked screenshot initialization failure",
        "Request a checked screenshot whose on-device checks fail to initialize. No image is attached.",
    ),
    SCREENSHOT_TIMEOUT(
        "Checked screenshot eight-second timeout",
        "Request a checked screenshot whose checks exceed the eight-second limit. No image is attached.",
    ),
    SCREENSHOT_LATE_RESULT(
        "Checked screenshot late result discarded",
        "A recognizer result arriving after the eight-second limit is discarded and never reaches the model.",
    ),
}

internal fun availableFailureScenarios(
    nativePdf: Boolean,
    automation: Boolean,
    screenshot: Boolean,
    shareDemo: Boolean,
): List<FailureScenario> = FailureScenario.entries.filter { scenario ->
    when (scenario) {
        FailureScenario.DOCUMENT_REPLACEMENT, FailureScenario.DOCUMENT_INVALIDATION -> shareDemo
        FailureScenario.NATIVE_PDF_INTERRUPTION -> nativePdf
        FailureScenario.SENSITIVE_HANDOFF -> automation
        FailureScenario.CHECKED_SCREENSHOT, FailureScenario.SCREENSHOT_REFUSED,
        FailureScenario.SCREENSHOT_INITIALIZATION_FAILURE, FailureScenario.SCREENSHOT_TIMEOUT,
        FailureScenario.SCREENSHOT_LATE_RESULT -> screenshot
        else -> true
    }
}

internal fun availableFailureScenarios(context: Context): List<FailureScenario> = availableFailureScenarios(
    nativePdf = PdfDemo.enabled,
    automation = UiOperationCapability.query(context) != UiOperationCapability.NotInstalled,
    // Queried through the public capability seam so a Host build without the
    // screenshot module reports NotInstalled instead of enabling the scenario.
    screenshot = ScreenshotCapability.query(context) != ScreenshotCapability.NotInstalled,
    shareDemo = ShareDemo.enabled,
)

/**
 * Start [scenario] in the demo Host. Returns the Task for scenarios driven by
 * a scripted model, or null for the Logistics demo scenarios, which the
 * caller opens in their own Activity. Throws when the capability required by
 * the scenario is not packaged in this Host build.
 */
internal fun launchFailureScenario(app: HostApplication, scenario: FailureScenario): TaskHandle? {
    check(scenario in availableFailureScenarios(app)) {
        "Failure scenario ${scenario.title} is not available in this Host build"
    }
    val inquiry = app.inquiry
    return when (scenario) {
        FailureScenario.BACKGROUND_WAIT ->
            inquiry.submit(TaskRequest(QUESTION_DEMO_INSTRUCTION, SCRIPTED_QUESTION))
        FailureScenario.PROCESS_INTERRUPTION ->
            inquiry.submit(TaskRequest("Test recovery after a counter update", RECOVERY))
        FailureScenario.CANCELLATION ->
            inquiry.submit(TaskRequest("Review this week's meetings", REVIEW))
        FailureScenario.REJECTION ->
            inquiry.submit(TaskRequest("Toggle the pickup time on the December 10 note", EDIT_DEMO))
        FailureScenario.NETWORK_LOSS -> {
            app.reviewOnline.value = false
            inquiry.submit(
                TaskRequest(
                    "Try offline recovery",
                    NETWORK_REVIEW,
                    limits = TaskLimits(networkWaitTimeoutMillis = NETWORK_DEMO_WAIT_MILLIS),
                ),
            )
        }
        FailureScenario.MODEL_RETRY ->
            inquiry.submit(TaskRequest("Retry a partial model response", FAILURE_RETRY_MODEL))
        FailureScenario.DOCUMENT_REPLACEMENT ->
            inquiry.submit(TaskRequest("Share the sample PDF", SHARE_DEMO_MODEL))
        FailureScenario.NATIVE_PDF_INTERRUPTION ->
            inquiry.submit(TaskRequest(SUMMARIZE_MEETINGS, SCRIPTED))
        FailureScenario.SENSITIVE_HANDOFF ->
            inquiry.submit(TaskRequest("Reach a sensitive screen", FAILURE_SENSITIVE_MODEL))
        FailureScenario.CHECKED_SCREENSHOT -> {
            FailureScenarioFakes.screenshotMode = FailureScenarioFakes.ScreenshotMode.REFUSED
            inquiry.submit(TaskRequest("Request a checked screenshot", FAILURE_SCREENSHOT_MODEL))
        }
        FailureScenario.SCREENSHOT_REFUSED -> {
            FailureScenarioFakes.screenshotMode = FailureScenarioFakes.ScreenshotMode.REFUSED
            inquiry.submit(TaskRequest("Request a checked screenshot", FAILURE_SCREENSHOT_MODEL))
        }
        FailureScenario.SCREENSHOT_INITIALIZATION_FAILURE -> {
            FailureScenarioFakes.screenshotMode = FailureScenarioFakes.ScreenshotMode.INITIALIZATION_FAILURE
            inquiry.submit(TaskRequest("Request a checked screenshot", FAILURE_SCREENSHOT_MODEL))
        }
        FailureScenario.SCREENSHOT_TIMEOUT -> {
            FailureScenarioFakes.screenshotMode = FailureScenarioFakes.ScreenshotMode.TIMEOUT
            inquiry.submit(TaskRequest("Request a checked screenshot", FAILURE_SCREENSHOT_MODEL))
        }
        FailureScenario.SCREENSHOT_LATE_RESULT -> {
            FailureScenarioFakes.screenshotMode = FailureScenarioFakes.ScreenshotMode.LATE_RESULT
            inquiry.submit(TaskRequest("Request a checked screenshot", FAILURE_SCREENSHOT_MODEL))
        }
        FailureScenario.DOCUMENT_INVALIDATION ->
            inquiry.submit(TaskRequest("Read then release a document", FAILURE_DOCUMENT_INVALIDATION_MODEL))
    }
}

/** Restore the fixed demo data every scenario starts from. */
internal fun resetFailureScenarioData(app: HostApplication) {
    FailureScenarioFakes.reset()
    app.reviewOnline.value = true
    app.notes.reset()
    ShareDemo.reset(app)
    app.recovery.reset()
    runBlocking {
        app.inquiry.authorizations.list().forEach { app.inquiry.authorizations.revoke(it.id) }
    }
}
