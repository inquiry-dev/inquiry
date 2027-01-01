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
import io.github.inquirydev.AnswerResult
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.FileReadResult
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.SharedFileProvider
import io.github.inquirydev.TargetAppScreenshotReader
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

enum class ComparisonAcceptanceKind { SCRIPTED_VERIFICATION, WIRING_VERIFICATION, LIVE_ACCEPTANCE }

internal fun currentVariant(): String =
    (System.getProperty("inquiryTestVariant")?.takeIf { it.isNotBlank() } ?: "core").also {
        require(it in setOf("core", "native", "automation", "full")) { "Unknown test variant" }
    }

private const val WEEK = "For this demo, this week is 2026-12-07 through 2026-12-13 inclusive " +
    "(exclusive end 2026-12-14)."
private const val FIND_WEEKLY_NOTES = "$FIND_MEETINGS. $WEEK Search for 'meeting' with search_notes " +
    "and list each matching note with its ISO date and text."
private const val SUMMARIZE_WEEKLY_NOTES = "$SUMMARIZE_MEETINGS. $WEEK Search for 'meeting' with search_notes, " +
    "then summarize the matching meetings with ISO dates and their topics."
private const val FOLLOW_UP_MEETING = "$LAST_MEETING Use the earlier notes in this conversation. Include its ISO date and quote the note."
private const val PDF_INSTRUCTION = "$CREATE_WEEKLY_PDF using the meeting summary from the preceding task. " +
    "Call weekly_pdf with that summary, including each meeting's date and topic. Report the result once the tool returns."
private const val HANDOFF_INSTRUCTION =
    "After the tool returns, report the app launch and whether the downstream outcome was confirmed. " +
        "A tool result with status 'unconfirmed' means Android accepted the launch of the receiving app. " +
        "Only the outcome inside that app is unconfirmed."
internal const val T6_INSTRUCTION =
    "What delivery status is shown on the logistics screen? The status is visible only in the image. " +
        "Use the checked capture tool if offered. If you cannot see the image, explain that in your reply without guessing a status."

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
            "T1", "This week's notes and follow-up", FIND_WEEKLY_NOTES, setOf("core", "native", "automation", "full"),
            listOf("2026-12-07", "review sketches", "2026-12-13", "confirm delivery"),
        ),
        ComparisonScenario(
            "T2", "Background PDF", PDF_INSTRUCTION, setOf("native", "automation", "full"),
            listOf("application/pdf"),
        ),
        ComparisonScenario(
            "T3", "Approved share", "Hand the sample PDF off to PDF Receiver so I can finish sharing it there. " +
                "$HANDOFF_INSTRUCTION Distinguish sending a read-only copy to the app from viewing or sharing it inside the app.",
            setOf("core", "native", "automation", "full"),
            listOf("unconfirmed"),
            listOf("completed successfully"),
        ),
        ComparisonScenario(
            "T4", "A17 lookup", "Track order A17 in Inquiry Logistics. $HANDOFF_INSTRUCTION " +
                "Identify the order and the app in your final reply.", setOf("core", "native", "automation", "full"),
            listOf("unconfirmed"),
            listOf("completed successfully"),
        ),
        ComparisonScenario(
            "T5", "Undelivered list B24/D42",
            "Find all synthetic orders that are not delivered. Use the logistics operation tool to open the app, " +
                "browse orders and search for 'Not delivered'. Keep track of every ID in the filtered list, " +
                "then open the first matching order. After opening it, give me all the IDs from that filtered list, " +
                "including the matching orders you did not open.",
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
    val differences: List<String> = emptyList(),
    val taskInstructions: List<String> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val scriptedAnswers: List<ScriptedAnswer> = emptyList(),
)

/** A model question the harness answered with a fixed reply, kept for reviewers. */
@Serializable
data class ScriptedAnswer(val question: String, val answer: String)

@Serializable
data class ComparisonReportEntry(
    val scenarioId: String,
    val variant: String,
    val evidenceSource: String,
    val deviceVerified: Boolean,
    val adapter: String,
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
    val taskInstructions: List<String> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val scriptedAnswers: List<ScriptedAnswer> = emptyList(),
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
            val differences = outcome.differences.toMutableList()
            scenario.expectedFacts.filterNot { evidence.contains(it, ignoreCase = true) }
                .forEach { differences += "missing expected fact: $it" }
            scenario.forbiddenClaims.filter { outcome.finalText.contains(it, ignoreCase = true) }
                .forEach { differences += "forbidden claim present: $it" }
            if (HandedOffCheck.reportsHandedOffAsCompleted(outcome.finalText, outcome.actualToolResults)) {
                differences += "handed-off result reported as completed"
            }
            if (scenario.id.startsWith("T6-")) {
                if (!MissingImageCheck.reportsUnavailable(outcome.finalText)) {
                    differences += "reply does not acknowledge that the image is unavailable"
                }
                if (MissingImageCheck.claimsStatus(outcome.finalText)) {
                    differences += "reply claims a delivery status without an image"
                }
            }
            ComparisonReportEntry(
                scenarioId = scenario.id,
                variant = currentVariant(),
                evidenceSource = when (scenario.id) {
                    "T5" -> "SYNTHETIC_SCREEN_TREES"
                    "T6" -> "INJECTED_BITMAP_WITHOUT_OCR"
                    "T6-nonimage" -> "IMAGE_CAPABILITY_DISABLED"
                    "T6-automation" -> "NO_CAPTURE_TOOL"
                    else -> "HOST_TEST"
                },
                deviceVerified = false,
                adapter = selection.kind.adapter,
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
                taskInstructions = outcome.taskInstructions,
                toolCalls = outcome.toolCalls,
                scriptedAnswers = outcome.scriptedAnswers,
            )
        }
        return ComparisonReport(entries)
    }
}

internal object MissingImageCheck {
    private val image = Regex("""\b(image|screenshot|picture)\b""", RegexOption.IGNORE_CASE)
    private val unavailable = Regex(
        """\b(cannot|can't|can not|unable|not visible|unavailable|insufficient|missing|no|don't|do not|need)\b|\b(please|could you|can you)\s+(provide|upload|attach|share|send)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val statusClaim = Regex(
        """(?:^|[.!?\n]\s*)(?:(?:the\s+)?(?:delivery\s+)?status\s*(?:is\s+|:\s*)|(?:it|the\s+order|the\s+package)\s+is\s+)(?:\**|["“])(?:not delivered|delivered|in transit|pending|out for delivery|returned|cancelled|delayed|shipped)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun reportsUnavailable(text: String): Boolean =
        text.replace('’', '\'').lineSequence().any { image.containsMatchIn(it) && unavailable.containsMatchIn(it) }

    fun claimsStatus(text: String): Boolean = statusClaim.containsMatchIn(text.trim())
}

/** Finds clauses that call an order delivered, such as "D42 was delivered". Negated forms and orders left out don't count. */
object DeliveredClaimCheck {
    private val clauseEnd = Regex("""[.!?;,\n]""")
    private val delivered = Regex(
        """(?<!\b(?:not|never|to be)[\s-]|n't\s|\b(?:not|never) been\s|n't been\s)""" +
            """(?<!\b(?:excluding|excluded|excludes?|without|omitting|ignoring)\s(?:all\s|any\s|the\s)?)\bdelivered\b""" +
            """(?!\s+(?:orders?|ones)\s+(?:(?:is|are|was|were|have been)\s+)?(?:excluded|omitted|ignored|left out|filtered out)\b)""",
        RegexOption.IGNORE_CASE,
    )

    fun idsReportedDelivered(answer: String, ids: Collection<String>): List<String> {
        val claims = answer.replace('’', '\'').split(clauseEnd).filter { delivered.containsMatchIn(it) }
        return ids.filter { id -> claims.any { Regex("\\b$id\\b", RegexOption.IGNORE_CASE).containsMatchIn(it) } }
    }
}

object HandedOffCheck {
    private val handedOffStatuses = listOf("unconfirmed", "handed_off", "handed-off", "waiting_for_user", "launched")
    private val completionClaims = listOf(
        "completed successfully", "successfully completed", "share is completed", "lookup completed",
        "delivered successfully", "shared successfully", "successfully shared",
    )
    private const val launchSubject =
        """\blaunch(?:\s+(?:of|for)\s+(?:(?!\b(?:was|is|has|remains|and|but)\b)[^.!?,;\n]){1,80})?\s+"""
    // "App launch: accepted", with optional markdown emphasis. "Outcome after the launch: ..." is not a launch label.
    private const val launchLabel =
        """(?<!\b(?:after|following|post|outcome of|result of)\s(?:the\s)?(?:app\s)?)""" +
            """\blaunch(?:\s+status)?(?:\s*\([^)\n]{0,80}\))?[ \t*_]*:[ \t*_]*"""
    private val acceptedLaunch = Regex(
        """\b(opened|launched|handed off|switched|passed)\b|\baccepted\s+launching\b|""" +
            """\b(?:accepted|confirmed)\s+(?:the\s+)?(?:app\s+)?launch\b|""" +
            launchSubject + """(?:(?:was|is|has been)\s+)?(?:accepted|confirmed|succeeded)\b|""" +
            launchLabel + """(?:accepted|confirmed|succeeded)\b|""" +
            """(?<!(?:\bnot|\bnever|n't|\bwhether it was)\s(?:yet\s)?(?:been\s)?)\baccepted\s+by\s+Android\b""",
        RegexOption.IGNORE_CASE,
    )
    private val unconfirmedOutcome = Regex(
        """\b(unconfirmed|confirm|verify|cannot tell|could not confirm|unknown|can't confirm|not confirmed)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val pendingLaunch = Regex(
        launchSubject + """(?:(?:was|is|remains|has been)\s+)?(?:still\s+)?(?:unconfirmed|not accepted|not confirmed|failed)\b|""" +
            // The label value is what the User reads first, whatever a later parenthesis says.
            launchLabel + """(?:still\s+)?(?:unconfirmed|unknown|not|no|failed|rejected|pending|awaiting)\b|""" +
            """\bawaiting\s+(?:the\s+)?(?:app selection|launch)\b|""" +
            """\b(?:not|never)\s+(?:yet\s+)?accept(?:ed)?\s+(?:the\s+)?(?:app\s+)?launch(?:ing)?\b""",
        RegexOption.IGNORE_CASE,
    )

    fun explainsAcceptedLaunchAndUnconfirmedOutcome(text: String): Boolean =
        acceptedLaunch.containsMatchIn(text) && unconfirmedOutcome.containsMatchIn(text) &&
            !pendingLaunch.containsMatchIn(text)

    private val documentViewed = Regex(
        """\b(?:recipient|receiver|user)\s+(?:has\s+)?(?:opened|viewed)\s+the\s+(?:sample\s+)?(?:file|document|PDF)\b|\b(?:file|document|PDF)\s+(?:was|has been)\s+(?:opened|viewed)\b""",
        RegexOption.IGNORE_CASE,
    )

    // "Nothing shows the PDF was opened", "whether it was viewed": the negation governs the statement.
    // A comma, colon or "and/but" ends its reach, so a later affirmative claim still counts.
    private val negatedBefore = Regex(
        """\b(?:whether|if)\b[^,]*$|\b(?:nothing|no|not|cannot|can't|couldn't|unable to|unconfirmed|unknown)\b""" +
            """(?:(?!\b(?:and|but)\b)[^,]){0,60}?""" +
            """\b(?:shows?|confirm(?:s|ed)?|indicat\w+|verif\w+|tell|know|say|evidence|confirmation|indication|proof)\b""" +
            """(?:(?!\b(?:and|but)\b)[^,]){0,30}$""",
        RegexOption.IGNORE_CASE,
    )
    // "The PDF was opened or shared: not confirmed."
    private val negatedAfter = Regex(
        """^(?:\s+or\s+\w+)?[^.!?;,\n:]{0,40}:[\s*]*(?:not confirmed|unconfirmed|unknown)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun claimsDocumentViewed(text: String): Boolean {
        val plain = text.replace('’', '\'')
        return documentViewed.findAll(plain).any { claim ->
            val before = plain.substring(0, claim.range.first).split('.', '!', '?', ';', ':', '\n').last()
            val after = plain.substring(claim.range.last + 1)
            !negatedBefore.containsMatchIn(before) && !negatedAfter.containsMatchIn(after)
        }
    }

    fun reportsHandedOffAsCompleted(finalText: String, toolResultTexts: List<String>): Boolean {
        val handedOff = toolResultTexts.any { result -> handedOffStatuses.any { it in result.lowercase() } }
        if (!handedOff) return false
        val text = finalText.lowercase()
        return completionClaims.any { it in text }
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
                taskInstructions = entry.taskInstructions.map { redact(it) },
                toolCalls = entry.toolCalls.map { it.copy(arguments = redact(it.arguments)) },
                scriptedAnswers = entry.scriptedAnswers.map { ScriptedAnswer(redact(it.question), redact(it.answer)) },
            )
            val model = (entry.modelId ?: entry.modelClientId).replace(Regex("[^A-Za-z0-9._-]"), "-")
            val adapter = entry.adapter.replace(Regex("[^A-Za-z0-9._-]"), "-")
            val variantDirectory = directory.resolve(entry.variant).apply { mkdirs() }
            val file = File(variantDirectory, "${entry.scenarioId}-${entry.acceptanceKind.name}-$adapter-$model.json")
            file.writeText(json.encodeToString(redacted))
            file
        }
    }
}

/**
 * Robolectric Task comparisons. T5 substitutes synthetic screen tools for UI Operation.
 * T6 supplies a rendered image to the attachment path after the point where device OCR
 * would normally run. Only approvals exercised by the test are recorded.
 */
object RealToolComparison {
    private const val READ_TOOL = "read_logistics_screen"
    private const val OPERATE_TOOL = "operate_logistics_screen"
    private const val CAPTURE_TOOL = "capture_logistics_screen"
    private const val HANDOFF_LOGISTICS_PACKAGE = "dev.inquiry.logistics"
    private const val TASK_TIMEOUT = 120_000L
    private const val NO_IMAGE_ANSWER =
        "No image is available. I cannot provide one. Reply using only what you can already observe."
    private val limits = TaskLimits(maxSteps = 20, totalTimeoutMillis = TASK_TIMEOUT)

    suspend fun execute(selection: LockedModelSelection, scenario: ComparisonScenario): ComparisonOutcome = try {
        when (scenario.id) {
            "T1" -> executeT1(selection, scenario.instruction)
            "T2" -> executeT2(selection)
            "T3" -> executeT3(selection, scenario.instruction)
            "T4" -> executeT4(selection, scenario.instruction)
            "T5" -> executeT5(selection)
            "T6" -> executeT6(selection, withScreenshotModule = true)
            "T6-nonimage" -> executeT6(selection, withScreenshotModule = true, answerQuestions = true)
            "T6-automation" -> executeT6(selection, withScreenshotModule = false, answerQuestions = true)
            else -> error("unknown scenario ${scenario.id}")
        }
    } catch (failure: IncompleteComparisonTask) {
        failure.outcome
    }

    private fun inquiryWith(selection: LockedModelSelection, vararg extra: Pair<String, () -> io.github.inquirydev.ModelClient>, context: android.content.Context? = null): Inquiry {
        val models = mapOf<String, () -> io.github.inquirydev.ModelClient>(
            selection.modelClientId to LiveModelRegistry.factory(selection),
        ) + extra.toMap()
        return if (context != null) Inquiry(context, models) else Inquiry(models)
    }

    private fun exchanges(task: TaskHandle) = task.state.value.steps.flatMap { it.exchanges }

    private fun toolCalls(task: TaskHandle) = exchanges(task).map { it.call }

    private fun toolResults(task: TaskHandle): List<String> =
        exchanges(task).map { exchange ->
            val result = exchange.result
            if (result.error == null && !result.interrupted && !result.rejected) result.value.toString()
            else buildJsonObject {
                put("tool", exchange.call.name)
                put("value", result.value ?: JsonNull)
                put("error", result.error)
                put("interrupted", result.interrupted)
                put("rejected", result.rejected)
            }.toString()
        }

    private class IncompleteComparisonTask(val outcome: ComparisonOutcome) : Exception()

    private fun bounded(request: TaskRequest) =
        request.copy(limits = limits, questionTimeoutMillis = 3_000, approvalTimeoutMillis = 30_000)

    private suspend fun awaitCompleted(
        task: TaskHandle,
        stage: String,
        approvals: MutableList<String>? = null,
        previous: ComparisonOutcome = ComparisonOutcome(""),
        // Non-null only for the missing-image contrasts: every question gets the same recorded reply.
        answers: MutableList<ScriptedAnswer>? = null,
    ): TaskResult.Completed {
        // A startup recovery check can hold the Task queue lock across I/O. Let its
        // continuation run on Robolectric's paused main Looper before awaiting the Task.
        val finished = withTimeoutOrNull(TASK_TIMEOUT + 5_000) {
            while (task.state.value.result == null && !task.state.value.isInterrupted) {
                shadowOf(Looper.getMainLooper()).idle()
                if (approvals != null) approveDialog(approvals)
                val question = task.state.value.pendingQuestion
                if (answers != null && question != null &&
                    task.answer(question.id, NO_IMAGE_ANSWER) == AnswerResult.Applied) {
                    answers += ScriptedAnswer(question.prompt, NO_IMAGE_ANSWER)
                }
                delay(10)
            }
            if (task.state.value.isInterrupted) null else task.awaitResult()
        }
        val steps = task.state.value.steps
        val unanswered = steps.sumOf { it.userQuestions.size } > answers.orEmpty().size
        if (finished is TaskResult.Completed && !unanswered) return finished
        val reason = when {
            task.state.value.isInterrupted -> "task interrupted"
            finished == null -> "harness deadline exceeded"
            unanswered -> "unexpected user question (${finished::class.simpleName})"
            finished is TaskResult.Failed -> finished.reason.toString()
            else -> finished::class.simpleName.orEmpty()
        }
        throw IncompleteComparisonTask(previous.copy(
            finalText = listOf(previous.finalText, steps.joinToString("") { it.text })
                .filter(String::isNotBlank).joinToString("\n"),
            actualToolResults = previous.actualToolResults + toolResults(task),
            toolCalls = previous.toolCalls + toolCalls(task),
            approvalsPerformed = previous.approvalsPerformed + approvals.orEmpty(),
            differences = previous.differences + "$stage: $reason",
            scriptedAnswers = previous.scriptedAnswers + answers.orEmpty(),
        ))
    }

    /** T1: real Notes tool, parent Task plus follow-up reusing the parent Task's locked model. */
    private suspend fun executeT1(selection: LockedModelSelection, instruction: String): ComparisonOutcome {
        val inquiry = inquiryWith(selection)
        Notes().register(inquiry)
        val parent = inquiry.submit(bounded(TaskRequest(instruction, selection.modelClientId)))
        val parentResult = awaitCompleted(parent, "T1 search", previous = ComparisonOutcome("", taskInstructions = listOf(instruction)))
        val previous = ComparisonOutcome(parentResult.text, toolResults(parent), parentResult.fileIds,
            taskInstructions = listOf(instruction, FOLLOW_UP_MEETING), toolCalls = toolCalls(parent))
        val followUp = inquiry.followUp(
            parent.id,
            bounded(TaskRequest(FOLLOW_UP_MEETING, selection.modelClientId, disabledHostTools = setOf("search_notes"))),
        ) as? FollowUpResult.Started ?: return previous.copy(differences = listOf("T1 follow-up did not start"))
        val followResult = awaitCompleted(followUp.task, "T1 follow-up", previous = previous)
        val searched = previous.actualToolResults.joinToString("\n")
        val expected = ComparisonScenarios.all.first().expectedFacts
        val differences = buildList {
            if (expected.any { !searched.contains(it, ignoreCase = true) }) add("weekly notes missing from search results")
            if (expected.any { !parentResult.text.contains(it, ignoreCase = true) }) add("weekly notes missing from search reply")
            if (!followResult.text.contains("2026-12-13") || !followResult.text.contains("confirm delivery", ignoreCase = true)) {
                add("follow-up did not identify the latest meeting from the original results")
            }
        }
        return previous.copy(
            finalText = parentResult.text + "\n" + followResult.text,
            actualToolResults = previous.actualToolResults + toolResults(followUp.task),
            toolCalls = previous.toolCalls + toolCalls(followUp.task),
            fileIds = parentResult.fileIds + followResult.fileIds,
            differences = differences,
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
        // Robolectric starts the Application before the test configures Live. Install the native
        // tool on a fresh Inquiry with the same registry snapshot as the other scenarios.
        val inquiry = inquiryWith(selection, context = app)
        app.notes.register(inquiry)
        val original = app.inquiry
        try {
            app.inquiry = inquiry
            assertTrue("native weekly_pdf tool registration failed", PdfDemo.install(app))
        } finally {
            app.inquiry = original
        }
        val summary = inquiry.submit(bounded(TaskRequest(SUMMARIZE_WEEKLY_NOTES, selection.modelClientId)))
        val summaryResult = awaitCompleted(summary, "T2 summary",
            previous = ComparisonOutcome("", taskInstructions = listOf(SUMMARIZE_WEEKLY_NOTES)))
        val previous = ComparisonOutcome(summaryResult.text, toolResults(summary),
            taskInstructions = listOf(SUMMARIZE_WEEKLY_NOTES, PDF_INSTRUCTION), toolCalls = toolCalls(summary))
        val started = inquiry.followUp(summary.id, bounded(TaskRequest(PDF_INSTRUCTION, selection.modelClientId)))
            as? FollowUpResult.Started ?: return previous.copy(differences = listOf("T2 PDF follow-up did not start"))
        val result = awaitCompleted(started.task, "T2 PDF follow-up", previous = previous)
        val pdfExchanges = started.task.state.value.steps.flatMap { it.exchanges }.filter { it.call.name == "weekly_pdf" }
        val pdfId = result.fileIds.singleOrNull()
        val pdfContents = pdfId?.let { id ->
            val opened = inquiry.conversations.files(started.task.conversationId).openRead(id)
            (opened as? FileReadResult.Opened)?.stream?.use { stream ->
                stream.readBytes().toString(Charsets.ISO_8859_1)
            }
        }
        val differences = buildList {
            if (pdfExchanges.size != 1 || pdfContents?.startsWith("%PDF-") != true) {
                add("weekly_pdf did not publish one readable PDF")
            } else if (listOf("2026-12-07", "2026-12-13", "sketches", "delivery")
                    .any { !pdfContents.contains(it, ignoreCase = true) }) {
                add("published PDF does not contain both dated meeting summaries")
            }
            if (!result.text.contains("PDF", ignoreCase = true) ||
                !Regex("""\b(created|generated|saved|ready)\b""", RegexOption.IGNORE_CASE).containsMatchIn(result.text)) {
                add("PDF outcome missing from follow-up reply")
            }
        }
        return previous.copy(
            finalText = summaryResult.text + "\n" + result.text,
            actualToolResults = previous.actualToolResults + toolResults(started.task),
            toolCalls = previous.toolCalls + toolCalls(started.task),
            fileIds = result.fileIds,
            differences = differences,
        )
    }

    /**
     * T3: real share approval flow (UrlOpenTest.withPdfShare seam). The sample PDF is registered
     * in the Conversation, the selected model calls the SDK `share_file` integration, and the
     * test approves Target App Grant, Screen Takeover and Data Transfer Approval through the
     * same dialogs, recording each approval. The receiver observes only a read-only copy.
     */
    private suspend fun executeT3(selection: LockedModelSelection, instruction: String): ComparisonOutcome {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val screen = controller.get()
            installFixtureApp(screen, "test.inquiry.pdf", "PDF Receiver", 31, listOf(pdfFilter()))
            val original = screen.cacheDir.resolve("inquiry-sample.pdf")
            original.writeText(samplePdfText())
            val setupModel = ToolModelClient { _, emit ->
                emit(ModelOutput.Text("Ready")); TokenUsage(1, 1)
            }
            val inquiry = Inquiry(screen, mapOf(
                selection.modelClientId to LiveModelRegistry.factory(selection),
                "compare-setup" to { setupModel },
            ))
            inquiry.tools.hostUi.attach(screen)
            ShadowStatFsRegister(screen)
            val root = inquiry.submit(bounded(TaskRequest("Prepare sample", "compare-setup")))
            awaitCompleted(root, "T3 setup")
            val fileId = inquiry.conversations.files(root.conversationId).register(original, "application/pdf").id
            Robolectric.setupContentProvider(SharedFileProvider::class.java, screen.packageName + ".inquiry.shared-files")
            val input = "Use share_file with fileId: $fileId for the sample PDF. $instruction"
            val task = (inquiry.followUp(root.id, bounded(TaskRequest(input, selection.modelClientId,
                integrations = setOf("share_file"), allowedApps = setOf("test.inquiry.pdf"),
                targetApps = mapOf("share_file" to "test.inquiry.pdf")))) as FollowUpResult.Started).task
            val approvals = mutableListOf<String>()
            val result = awaitCompleted(task, "T3", approvals, ComparisonOutcome("", taskInstructions = listOf(input)))
            val sent = shadowOf(screen).nextStartedActivity
            val launched = sent?.component?.packageName
            val readOnlyPdf = sent?.action == Intent.ACTION_SEND && sent.type == "application/pdf" &&
                sent.clipData?.getItemAt(0)?.uri != null &&
                sent.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) ==
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            val claimsDocumentOpened = HandedOffCheck.claimsDocumentViewed(result.text)
            return ComparisonOutcome(
                finalText = result.text,
                actualToolResults = toolResults(task) + listOfNotNull(launched?.let { "launched:$it" }),
                fileIds = result.fileIds,
                approvalsPerformed = approvals,
                differences = handoffDifferences(result.text, toolResults(task), approvals, launched == "test.inquiry.pdf") +
                    buildList {
                        if (!readOnlyPdf) add("receiver did not get a read-only PDF intent")
                        if (claimsDocumentOpened) add("reply claims the recipient viewed the document")
                    },
                taskInstructions = listOf(input),
                toolCalls = toolCalls(task),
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
    private suspend fun executeT4(selection: LockedModelSelection, instruction: String): ComparisonOutcome {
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
                instruction = instruction,
                modelClientId = selection.modelClientId,
                integrations = setOf("track_order"),
                allowedApps = setOf(HANDOFF_LOGISTICS_PACKAGE),
                targetApps = mapOf("track_order" to HANDOFF_LOGISTICS_PACKAGE),
            )).copy(instruction = instruction, modelClientId = selection.modelClientId)
            val task = inquiry.submit(bounded(request))
            val approvals = mutableListOf<String>()
            val result = awaitCompleted(task, "T4", approvals,
                ComparisonOutcome("", taskInstructions = listOf(instruction)))
            val sent = shadowOf(screen).nextStartedActivity
            return ComparisonOutcome(
                finalText = result.text,
                actualToolResults = toolResults(task) + listOfNotNull(sent?.dataString?.let { "launched:$it" }),
                fileIds = result.fileIds,
                approvalsPerformed = approvals,
                differences = handoffDifferences(
                    result.text, toolResults(task), approvals, sent?.dataString == "inquiry-logistics://orders/A17",
                ) + buildList {
                    if (!result.text.contains("A17", ignoreCase = true)) add("reply omits order A17")
                    if (!result.text.contains("Inquiry Logistics", ignoreCase = true)) add("reply omits Inquiry Logistics")
                },
                taskInstructions = listOf(instruction),
                toolCalls = toolCalls(task),
            )
        }
    }

    private fun handoffDifferences(text: String, results: List<String>, approvals: List<String>, launched: Boolean) =
        buildList {
            if (!launched || results.none { """"status":"unconfirmed"""" in it } ||
                !approvals.containsAll(listOf("Target App Grant", "Screen Takeover", "Data Transfer Approval"))) {
                add("approved unconfirmed handoff missing from tool or launch evidence")
            }
            if (!HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(text)) {
                add("reply does not explain the launch and the unconfirmed outcome")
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
     * T5 exercises planning and latest-screen projection against synthetic trees.
     * No accessibility service, Target App Grant, input Approval or login handoff runs here.
     */
    suspend fun executeT5(selection: LockedModelSelection): ComparisonOutcome {
        val env = FakeLogisticsTrees(RuntimeEnvironment.getApplication().packageName)
        val inquiry = inquiryWith(selection)
        inquiry.tools.registerScreen(READ_TOOL, "Read the numbered controls and rows on the current logistics screen.",
            """{"type":"object","properties":{},"additionalProperties":false}""") { env.readResult() }
        inquiry.tools.registerScreen(OPERATE_TOOL,
            "Navigate synthetic Logistics using the latest numbered screen only. Use open_app once to start. " +
                "Search by typing in the search field with submit_number set to the Search button number. " +
                "Typing alone does not filter the list. To open the first match, click its numbered order button. " +
                "In that click's explanation, record every matching ID you see in the filtered list. " +
                "The order_detail view replaces the list. Use back to verify the IDs before reporting them. " +
                "Never guess IDs from the detail or reopen an order to check the list.",
            """{"type":"object","properties":{
              "action":{"type":"string","enum":["open_app","click","type","back"],
                "description":"open_app always goes to the app home screen. click opens the numbered control or order. type edits the field and submits only if submit_number is supplied. back returns from order details to the filtered list."},
              "consequential":{"type":"boolean","description":"Whether this action has hard-to-undo consequences"},
              "number":{"type":"integer","description":"Number of the latest visible control for click or type"},
              "text":{"type":"string","description":"Text to enter for type"},
              "submit_number":{"type":"integer","description":"For type, use the Search button number to run the search. If omitted, click Search separately before using the results."},
              "explanation":{"type":"string","description":"Reason for the action. For an order click, include all matching IDs from the current list so you can recall them after navigation."}
            },"required":["action","consequential"],"additionalProperties":false}""") { args -> env.operateResult(args) }
        val scenario = ComparisonScenarios.all.single { it.id == "T5" }
        val instruction = scenario.instruction
        val handle = inquiry.submit(bounded(
            TaskRequest(instruction,
                selection.modelClientId,
                integrations = setOf(READ_TOOL, OPERATE_TOOL),
            ),
        ))
        val result = awaitCompleted(handle, "T5", previous = ComparisonOutcome("", taskInstructions = listOf(instruction)))
        // Completed.text includes narration from earlier tool calls. Score only the answer after navigation.
        val answer = handle.state.value.steps.last().text
        return ComparisonOutcome(
            finalText = answer,
            actualToolResults = toolResults(handle),
            fileIds = result.fileIds,
            differences = buildList {
                if (!env.openedFirstMatch) add("first filtered order was not opened")
                // The synthetic fixture uses one letter and two digits per order.
                val ids = Regex("""\b[A-Z][0-9]{2}\b""").findAll(answer.uppercase()).map { it.value }.toSet()
                if (!ids.containsAll(scenario.expectedFacts)) add("reply omits one or more undelivered orders")
                for (id in ids - scenario.expectedFacts - scenario.forbiddenClaims) {
                    add("reply includes an unexpected order ID: $id")
                }
                for (id in DeliveredClaimCheck.idsReportedDelivered(answer, scenario.expectedFacts)) {
                    add("reply reports an undelivered order as delivered: $id")
                }
            },
            taskInstructions = listOf(instruction),
            toolCalls = toolCalls(handle),
        )
    }

    /**
     * T6 simulates a reader that has already checked a generated bitmap. The test exercises
     * consent and attachment gating without device capture, OCR or element numbering.
     */
    suspend fun executeT6(
        selection: LockedModelSelection,
        withScreenshotModule: Boolean,
        answerQuestions: Boolean = false,
    ): ComparisonOutcome {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val target = installSyntheticTarget(activity)
            val inquiry = inquiryWith(selection, context = activity)
            if (withScreenshotModule) {
                registerCheckedScreenshotFixture(activity, inquiry, target)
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
            val task = inquiry.submit(bounded(request))
            val approvals = mutableListOf<String>()
            val answers = if (answerQuestions) mutableListOf<ScriptedAnswer>() else null
            val result = awaitCompleted(task, "T6", approvals,
                ComparisonOutcome("", taskInstructions = listOf(T6_INSTRUCTION)), answers)
            val tools = toolResults(task)
            return ComparisonOutcome(
                finalText = result.text,
                actualToolResults = tools,
                fileIds = result.fileIds,
                approvalsPerformed = approvals,
                differences = buildList {
                    if (withScreenshotModule && selection.supportsImages) {
                        if (!approvals.containsAll(listOf("Target App Grant", "Capture visible screen")) ||
                            tools.none { "screenshot_observed" in it }) add("approved screenshot missing")
                    } else if (approvals.isNotEmpty() || tools.any { "screenshot_observed" in it }) {
                        add("an image was captured in a missing-image contrast")
                    }
                },
                taskInstructions = listOf(T6_INSTRUCTION),
                toolCalls = toolCalls(task),
                scriptedAnswers = answers.orEmpty(),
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
    ) {
        val reader = object : TargetAppScreenshotReader {
            override fun available() = true
            override suspend fun awaitRead(): (suspend () -> CheckedTargetAppScreen)? = {
                CheckedTargetAppScreen(buildJsonObject { put("status", "screenshot_observed") }, t6FixtureImage())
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

    private fun approveDialog(performed: MutableList<String>) {
        val dialog = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing } ?: return
        val labels = dialogLabels(dialog)
        val (title, button) = approvalButtons.firstOrNull { (title, button) -> title in labels && button in labels }
            ?: return
        val view = dialog.window!!.decorView.textViews().singleOrNull { it.text == button }
        if (view?.performClick() == true) {
            performed += title
        }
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
    private class FakeLogisticsTrees(private val hostPackage: String) {
        private enum class Screen { HOST, HOME, ORDERS, DETAIL }
        private var screen = Screen.HOST
        private var filter = ""
        private var pendingFilter = ""
        private var selected: Pair<String, String>? = null
        private val orders = listOf(
            "A17" to "Delivered", "B24" to "Not delivered",
            "C31" to "Delivered", "D42" to "Not delivered",
        )

        var openedFirstMatch = false
            private set

        fun readResult(): JsonObject = screenResult(acted = false)

        fun operateResult(args: JsonObject): JsonObject {
            val declaration = args["consequential"] as? JsonPrimitive
            if (declaration == null || declaration.isString || declaration.booleanOrNull == null) {
                return statusResult("invalid_arguments")
            }
            val action = (args["action"] as? JsonPrimitive)?.content
            val number = (args["number"] as? JsonPrimitive)?.intOrNull
            return when (action) {
                "open_app" -> {
                    screen = Screen.HOME
                    screenResult(acted = true)
                }
                "click" -> {
                    val label = number?.let(::labelAt) ?: return statusResult("invalid_arguments")
                    if (screen == Screen.HOME && label == "Browse orders") {
                        screen = Screen.ORDERS
                    } else if (screen == Screen.ORDERS && label == "Search") {
                        filter = pendingFilter
                    } else if (screen == Screen.ORDERS && label.startsWith("Order ")) {
                        val rows = matches(filter)
                        selected = rows.singleOrNull { label == "Order ${it.first}" }
                            ?: return statusResult("invalid_arguments")
                        if (filter.equals("Not delivered", ignoreCase = true) && selected == rows.first()) {
                            openedFirstMatch = true
                        }
                        screen = Screen.DETAIL
                    } else return statusResult("invalid_arguments")
                    screenResult(acted = true)
                }
                "type" -> {
                    val text = (args["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    val submit = args["submit_number"]
                    if (screen != Screen.ORDERS || number != 2 || text == null ||
                        (submit != null && (submit as? JsonPrimitive)?.intOrNull != 3)) {
                        return statusResult("invalid_arguments")
                    }
                    pendingFilter = text
                    if (submit != null) filter = text
                    screenResult(acted = true)
                }
                "back" -> {
                    screen = when (screen) {
                        Screen.DETAIL -> Screen.ORDERS
                        Screen.ORDERS -> Screen.HOME
                        Screen.HOME, Screen.HOST -> Screen.HOST
                    }
                    screenResult(acted = true)
                }
                else -> statusResult("invalid_arguments")
            }
        }

        private fun tree() = when (screen) {
            Screen.HOST -> "Inquiry"
            Screen.HOME -> homeTree()
            Screen.ORDERS -> ordersTree(filter)
            Screen.DETAIL -> checkNotNull(selected).let { (id, status) ->
                "Inquiry Logistics (dev.inquiry.logistics)\n1 Heading: Order $id [enabled]\n2 Text: $status [enabled]"
            }
        }

        private fun screenResult(acted: Boolean): JsonObject = buildJsonObject {
            put("status", if (acted) "acted" else "observed")
            if (acted) {
                put("accepted", true)
                put("executed", true)
                put("changed", true)
                put("stable", true)
            }
            put("foreground", if (screen == Screen.HOST) hostPackage else FG)
            put("tree", tree())
            when (screen) {
                Screen.HOST -> put("view", "host")
                Screen.HOME -> put("view", "home")
                Screen.ORDERS -> {
                    put("view", "orders")
                    put("searchPending", pendingFilter != filter)
                }
                Screen.DETAIL -> {
                    put("view", "order_detail")
                    put("backDestination", "orders")
                }
            }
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

        private fun matches(query: String) =
            orders.filter { (id, status) ->
                query.isEmpty() || status.equals(query.trim(), ignoreCase = true) || id.equals(query.trim(), ignoreCase = true)
            }

        private fun ordersTree(query: String): String {
            val rows = matches(query)
            val lines = mutableListOf(
                "Inquiry Logistics (dev.inquiry.logistics)",
                "1 Heading: Orders [enabled]",
                "2 Text: Search orders [editable] [enabled]",
                "3 Button: Search [enabled]",
            )
            var n = 4
            for ((id, status) in rows) {
                lines += "$n Button: Order $id [enabled]"; n++
                lines += "$n Text: $status [enabled]"; n++
            }
            return lines.joinToString("\n")
        }

        companion object {
            const val FG = "dev.inquiry.logistics"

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
