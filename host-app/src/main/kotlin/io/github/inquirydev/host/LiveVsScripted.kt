package io.github.inquirydev.host

import io.github.inquirydev.ModelClient
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.anthropic.AnthropicCredential
import io.github.inquirydev.anthropic.AnthropicModelClient
import io.github.inquirydev.anthropic.AnthropicSettings
import io.github.inquirydev.openai.OpenAiModelClient
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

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
                OpenAiModelClient(config.endpoint, config.modelId, config.contextWindowTokens, config.supportsImages) {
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
                        supportsImages = config.supportsImages,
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
        execute: suspend (ComparisonScenario) -> ComparisonOutcome,
    ): ComparisonReport {
        val entries = scenarios.map { scenario ->
            val outcome = execute(scenario)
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
