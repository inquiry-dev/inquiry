package io.github.inquirydev.host

import android.content.Context
import io.github.inquirydev.ModelClient
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.PartialModelResponseException
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.UiOperationCapability
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking

internal const val FAILURE_RETRY_MODEL = "scripted-failure-retry"

/**
 * Debug-only developer menu entry point used by the demo Host. The release
 * stub has the same shape with no catalogue, labels, or models, so release
 * demo builds contain none of this code.
 */
internal object DeveloperMenu {
    fun menuTitle() = "Failure scenarios"
    fun resetTitle() = "Reset failure-scenario data"
    fun resetDoneText() = "Failure-scenario data reset"
    fun models(): Map<String, () -> ModelClient> = mapOf(FAILURE_RETRY_MODEL to ::failureRetryModel)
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
        "The scripted model breaks mid-response once; the Harness discards it and retries the step. " +
            "The Trace shows attempt 2 for the same step.",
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
        "In the Logistics demo, reach a protected screen, force-stop the Host App, reopen it and " +
            "continue by ID in the Inspector. No screen content is read before your own Continue.",
    ),
    CHECKED_SCREENSHOT(
        "Checked screenshot limits",
        "In the Logistics demo, request a checked screenshot. Initialization, the eight-second limit, " +
            "cancellation and late results never attach an unchecked image; the Trace keeps the reason.",
    ),
}

internal fun availableFailureScenarios(
    nativePdf: Boolean,
    automation: Boolean,
    screenshot: Boolean,
    shareDemo: Boolean,
): List<FailureScenario> = FailureScenario.entries.filter { scenario ->
    when (scenario) {
        FailureScenario.DOCUMENT_REPLACEMENT -> shareDemo
        FailureScenario.NATIVE_PDF_INTERRUPTION -> nativePdf
        FailureScenario.SENSITIVE_HANDOFF -> automation
        FailureScenario.CHECKED_SCREENSHOT -> screenshot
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
        FailureScenario.SENSITIVE_HANDOFF, FailureScenario.CHECKED_SCREENSHOT -> null
    }
}

/** Restore the fixed demo data every scenario starts from. */
internal fun resetFailureScenarioData(app: HostApplication) {
    app.reviewOnline.value = true
    app.notes.reset()
    app.recovery.reset()
    runBlocking {
        app.inquiry.authorizations.list().forEach { app.inquiry.authorizations.revoke(it.id) }
    }
}
