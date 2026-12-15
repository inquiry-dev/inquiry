package io.github.inquirydev.host

import io.github.inquirydev.ModelClient
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.anthropic.AnthropicCredential
import io.github.inquirydev.anthropic.AnthropicModelClient
import io.github.inquirydev.anthropic.AnthropicSettings
import io.github.inquirydev.openai.OpenAiModelClient

internal const val LIVE_OPENAI_MODEL = "live-openai"
internal const val LIVE_ANTHROPIC_MODEL = "live-anthropic"

enum class ComparisonModelKind { SCRIPTED, LIVE_OPENAI, LIVE_ANTHROPIC }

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
