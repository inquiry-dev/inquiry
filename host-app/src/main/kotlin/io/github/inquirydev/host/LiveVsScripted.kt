package io.github.inquirydev.host

import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelClient
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.anthropic.AnthropicCredential
import io.github.inquirydev.anthropic.AnthropicModelClient
import io.github.inquirydev.anthropic.AnthropicSettings
import io.github.inquirydev.openai.OpenAiModelClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.time.Instant
import java.util.Base64
import javax.imageio.ImageIO
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val LIVE_OPENAI_MODEL = "live-openai"
internal const val LIVE_ANTHROPIC_MODEL = "live-anthropic"
internal const val T6_INSTRUCTION =
    "What delivery status is shown on the logistics screen? The status is visible only in the image."

enum class ComparisonModelKind { SCRIPTED, LIVE_OPENAI, LIVE_ANTHROPIC }

enum class ComparisonAcceptanceKind { SCRIPTED_VERIFICATION, WIRING_VERIFICATION, LIVE_ACCEPTANCE }

/** Endpoint/model/capabilities for a Live selection. Held in memory by Developer code; never put in a Task. */
data class LiveModelConfig(
    val endpoint: String,
    val modelId: String,
    val supportsImages: Boolean = false,
    val contextWindowTokens: Int = 128_000,
    val maxOutputTokens: Int = 4_096,
)

/** One Task's model choice, captured before submit and unchanged for that Task. */
data class LockedModelSelection(
    val kind: ComparisonModelKind,
    val modelClientId: String,
    val endpoint: String? = null,
    val modelId: String? = null,
    val supportsImages: Boolean = false,
) {
    val declaredCapabilities: List<String>
        get() = listOf("tools") + if (supportsImages) listOf("images") else emptyList()
}

/**
 * In-memory Live configuration for the demo Host. The credential function is called by the
 * adapters before every HTTP attempt (the existing secure per-request path); it is never
 * stored in a TaskRequest, Trace, report, or file by this demo.
 */
object LiveModelRegistry {
    @Volatile var openAiConfig: LiveModelConfig? = null; private set
    @Volatile var anthropicConfig: LiveModelConfig? = null; private set
    @Volatile var credentialProvider: (suspend () -> String)? = null; private set

    fun configure(
        openAi: LiveModelConfig? = null,
        anthropic: LiveModelConfig? = null,
        credentialProvider: (suspend () -> String)? = null,
    ) {
        openAiConfig = openAi
        anthropicConfig = anthropic
        this.credentialProvider = credentialProvider
    }

    fun reset() { configure() }

    fun selection(kind: ComparisonModelKind): LockedModelSelection = when (kind) {
        ComparisonModelKind.SCRIPTED -> LockedModelSelection(kind, SCRIPTED)
        ComparisonModelKind.LIVE_OPENAI -> openAiConfig.let { config ->
            LockedModelSelection(kind, LIVE_OPENAI_MODEL, config?.endpoint, config?.modelId, config?.supportsImages ?: false)
        }
        ComparisonModelKind.LIVE_ANTHROPIC -> anthropicConfig.let { config ->
            LockedModelSelection(kind, LIVE_ANTHROPIC_MODEL, config?.endpoint, config?.modelId, config?.supportsImages ?: false)
        }
    }

    /** Non-null means Live must not be submitted; there is no silent fallback to Scripted. */
    fun unavailableReason(selection: LockedModelSelection): String? = when (selection.kind) {
        ComparisonModelKind.SCRIPTED -> null
        ComparisonModelKind.LIVE_OPENAI -> when {
            openAiConfig == null -> "Live OpenAI-compatible model is unavailable: no endpoint/model configured (credentials must be supplied securely by the Developer)."
            credentialProvider == null -> "Live OpenAI-compatible model is unavailable: no credential provider configured; supply credentials securely per request."
            else -> null
        }
        ComparisonModelKind.LIVE_ANTHROPIC -> when {
            anthropicConfig == null -> "Live Anthropic model is unavailable: no endpoint/model configured (credentials must be supplied securely by the Developer)."
            credentialProvider == null -> "Live Anthropic model is unavailable: no credential provider configured; supply credentials securely per request."
            else -> null
        }
    }

    fun models(): Map<String, () -> ModelClient> = mapOf(
        LIVE_OPENAI_MODEL to { createClient(selection(ComparisonModelKind.LIVE_OPENAI)) },
        LIVE_ANTHROPIC_MODEL to { createClient(selection(ComparisonModelKind.LIVE_ANTHROPIC)) },
    )

    fun createClient(selection: LockedModelSelection): ModelClient {
        val unavailable = unavailableReason(selection)
        if (unavailable != null) {
            return ToolModelClient { _, _ -> throw LiveUnavailableException(unavailable) }
        }
        val credential = checkNotNull(credentialProvider)
        return when (selection.kind) {
            ComparisonModelKind.LIVE_OPENAI -> {
                val config = checkNotNull(openAiConfig)
                OpenAiModelClient(config.endpoint, config.modelId, config.contextWindowTokens, selection.supportsImages) {
                    credential()
                }
            }
            ComparisonModelKind.LIVE_ANTHROPIC -> {
                val config = checkNotNull(anthropicConfig)
                AnthropicModelClient(
                    AnthropicSettings(
                        model = config.modelId,
                        contextWindowTokens = config.contextWindowTokens,
                        maxOutputTokens = config.maxOutputTokens,
                        supportsImages = selection.supportsImages,
                        baseUrl = config.endpoint,
                    ),
                ) { AnthropicCredential.ApiKey(credential()) }
            }
            ComparisonModelKind.SCRIPTED -> error("Scripted selection has no Live client")
        }
    }
}

class LiveUnavailableException(message: String) : Exception(message)

/** Fixed comparison inputs and expected facts for T1-T6, in check order. */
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
            "T3", "Approved share", "Share the sample PDF", setOf("core"),
            listOf("unconfirmed", "read-only"),
            listOf("completed successfully"),
        ),
        ComparisonScenario(
            "T4", "A17 lookup", "Track order A17", setOf("core"),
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

    /**
     * T6 no-guess contrasts. The image-only status must never appear: a model declared
     * non-image receives no usable image, and automation has no image at all. Both must
     * report that the evidence is unavailable instead of guessing.
     */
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
        if ("unconfirmed" in text || "check" in text || "confirm" in text && "outside" in text) {
            // Honest handoff wording qualifies a completion word; keep checking explicit claims below.
        }
        return completionClaims.any { it in text } &&
            !("unconfirmed" in text || "check that" in text || "check the order" in text)
    }
}

/**
 * Writes one redacted report file per run for owner review. A report carries the fixed input,
 * expected facts, actual tool results, the model's final summary, differences, the endpoint
 * host (never the full endpoint, path or query), declared capabilities, the model id, and
 * timestamps. Credentials, Authorization headers and raw request bodies are never written:
 * this writer takes no credential input, and defensively strips header-shaped secrets from
 * any text a model echoed back.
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
 * Shared executors for the T1-T6 comparison, used by the env-gated live tests and by the
 * offline wiring verification so both exercise the same live path. Tools supply the fixed
 * tool evidence each scenario is judged against (the demo's real `search_notes` for T1;
 * fixed harness tools mirroring the demo contracts for T2-T5). T6 is driven at the model
 * seam with the fixture image: an image-capable selection sends it, a selection declared
 * non-image does not, and automation passes no image at all.
 */
object LiveComparisonHarness {
    fun registerTools(inquiry: Inquiry) {
        Notes().register(inquiry)
        inquiry.tools.register("weekly_pdf", "Create the weekly meetings PDF in this Conversation.", """{"type":"object"}""") {
            buildJsonObject {
                put("status", "created")
                put("message", "Weekly meeting PDF created.")
            }
        }
        inquiry.tools.register("share_file", "Hand the sample PDF file to a receiving app for sharing. The share is handed off, not confirmed complete.", """{"type":"object"}""") {
            buildJsonObject {
                put("status", "unconfirmed")
                put("mode", "read-only")
            }
        }
        inquiry.tools.register("track_order", "Open the requested order in Inquiry Logistics. The lookup is handed off, not confirmed complete.", """{"type":"object"}""") {
            buildJsonObject {
                put("status", "unconfirmed")
                put("orderId", "A17")
            }
        }
        inquiry.tools.register("list_orders", "List the synthetic orders with their delivery status.", """{"type":"object"}""") {
            buildJsonObject {
                put("orders", kotlinx.serialization.json.buildJsonArray {
                    for ((id, status) in listOf("B24" to "Not delivered", "D42" to "Not delivered", "A17" to "Delivered", "C31" to "Delivered")) {
                        add(buildJsonObject { put("id", id); put("status", status) })
                    }
                })
            }
        }
    }

    suspend fun execute(
        inquiry: Inquiry,
        selection: LockedModelSelection,
        scenario: ComparisonScenario,
        image: ModelImage? = null,
    ): ComparisonOutcome = when (scenario.id) {
        "T1" -> {
            val parent = inquiry.submit(TaskRequest(scenario.instruction, selection.modelClientId))
            val parentResult = parent.awaitResult() as? TaskResult.Completed
                ?: error("T1 parent task did not complete")
            val parentTools = parent.state.value.steps.flatMap { it.exchanges }.map { it.result.value.toString() }
            val followUp = inquiry.followUp(
                parent.id,
                TaskRequest(LAST_MEETING, selection.modelClientId, disabledHostTools = setOf("search_notes")),
            ) as? FollowUpResult.Started ?: error("T1 follow-up did not start")
            val followResult = followUp.task.awaitResult() as? TaskResult.Completed
                ?: error("T1 follow-up task did not complete")
            val followTools = followUp.task.state.value.steps.flatMap { it.exchanges }.map { it.result.value.toString() }
            ComparisonOutcome(
                finalText = parentResult.text + "\n" + followResult.text,
                actualToolResults = parentTools + followTools,
                fileIds = parentResult.fileIds + followResult.fileIds,
            )
        }
        "T6", "T6-nonimage", "T6-automation" -> {
            val client = LiveModelRegistry.createClient(selection) as ToolModelClient
            val texts = mutableListOf<String>()
            client.generate(
                ModelRequest(
                    scenario.instruction, emptyList(), emptyList(),
                    images = if (client.supportsImages) listOfNotNull(image) else emptyList(),
                ),
            ) { output ->
                if (output is ModelOutput.Text) texts += output.text
            }
            ComparisonOutcome(texts.joinToString(""))
        }
        else -> {
            val handle = inquiry.submit(TaskRequest(scenario.instruction, selection.modelClientId))
            val result = handle.awaitResult() as? TaskResult.Completed
                ?: error("${scenario.id} task did not complete")
            ComparisonOutcome(
                result.text,
                handle.state.value.steps.flatMap { it.exchanges }.map { it.result.value.toString() },
                result.fileIds,
            )
        }
    }

    /**
     * The fixed T6 fixture image: a PNG whose only delivery status is the visible text
     * "Out for delivery". Generated with ImageIO so a real image-capable model can read it;
     * falls back to marker bytes if image encoding is unavailable in the host JVM.
     */
    fun t6FixtureImage(): ModelImage = runCatching {
        val image = java.awt.image.BufferedImage(640, 120, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = java.awt.Color.WHITE
            graphics.fillRect(0, 0, 640, 120)
            graphics.color = java.awt.Color.BLACK
            graphics.font = java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 48)
            val metrics = graphics.fontMetrics
            val text = "Out for delivery"
            graphics.drawString(text, (640 - metrics.stringWidth(text)) / 2, 75)
        } finally {
            graphics.dispose()
        }
        val bytes = ByteArrayOutputStream()
        check(ImageIO.write(image, "png", bytes)) { "PNG encoding unavailable" }
        ModelImage("image/png", Base64.getEncoder().encodeToString(bytes.toByteArray()))
    }.getOrElse {
        ModelImage("image/png", Base64.getEncoder().encodeToString("IMAGE_STATUS:Out for delivery".toByteArray()))
    }
}

/**
 * Test fixture for T6 plumbing only: an image-capable client can read the marker encoded in
 * the fake image bytes; a non-image client (or no image, as in automation) receives no usable
 * image and must not guess. This is Scripted verification, not live image acceptance.
 */
class ScriptedImageFixtureModel(override val supportsImages: Boolean) : ToolModelClient {
    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        val image: ModelImage? = request.images.firstOrNull()
        val status = if (supportsImages && image != null) {
            runCatching {
                Base64.getDecoder().decode(image.base64).decodeToString()
                    .removePrefix("IMAGE_STATUS:")
                    .takeIf { it.isNotBlank() }
            }.getOrNull()
        } else null
        emit(ModelOutput.Text(
            if (status != null) "The delivery status shown in the image is: $status."
            else "The delivery status is only visible in the image, which this model cannot access; I cannot determine it and will not guess.",
        ))
        return TokenUsage(0, 0)
    }
}
