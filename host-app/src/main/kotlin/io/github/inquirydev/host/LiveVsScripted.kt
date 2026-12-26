package io.github.inquirydev.host

import io.github.inquirydev.ModelClient
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.anthropic.AnthropicCredential
import io.github.inquirydev.anthropic.AnthropicModelClient
import io.github.inquirydev.anthropic.AnthropicSettings
import io.github.inquirydev.openai.OpenAiModelClient
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val configJson = Json { encodeDefaults = true }

internal const val LIVE_OPENAI_MODEL = "live-openai"
internal const val LIVE_ANTHROPIC_MODEL = "live-anthropic"

enum class ComparisonModelKind(val adapter: String) {
    SCRIPTED("scripted"), LIVE_OPENAI(LIVE_OPENAI_MODEL), LIVE_ANTHROPIC(LIVE_ANTHROPIC_MODEL),
}

/** Endpoint/model/capabilities for a Live selection. Only an opaque identifier enters a Task. */
@Serializable
data class LiveModelConfig(
    val endpoint: String,
    val modelId: String,
    val supportsImages: Boolean = false,
    val contextWindowTokens: Int = 128_000,
    val maxOutputTokens: Int = 4_096,
) {
    internal fun lock(kind: ComparisonModelKind): LockedModelSelection {
        // Include defaults so a change to capability or token limits also invalidates old registrations.
        val bytes = configJson.encodeToString(this).toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val fingerprint = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return LockedModelSelection(kind, "${kind.adapter}-$fingerprint", endpoint, modelId, supportsImages)
    }
}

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
 * Configure before registering factories in the Host. Each factory keeps its original provider
 * paired with its endpoint. Adapters request credentials on each HTTP attempt.
 */
object LiveModelRegistry {
    @Volatile var openAiConfig: LiveModelConfig? = null; private set
    @Volatile var anthropicConfig: LiveModelConfig? = null; private set
    @Volatile var credentialProvider: (suspend () -> String)? = null; private set

    @Synchronized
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

    private fun config(kind: ComparisonModelKind): LiveModelConfig? = when (kind) {
        ComparisonModelKind.LIVE_OPENAI -> openAiConfig
        ComparisonModelKind.LIVE_ANTHROPIC -> anthropicConfig
        ComparisonModelKind.SCRIPTED -> null
    }

    fun selection(kind: ComparisonModelKind): LockedModelSelection = selection(kind, allowImages = true)

    internal fun selection(kind: ComparisonModelKind, allowImages: Boolean): LockedModelSelection {
        val config = config(kind) ?: return LockedModelSelection(kind, kind.adapter)
        return (if (allowImages) config else config.copy(supportsImages = false)).lock(kind)
    }

    @Synchronized
    fun unavailableReason(selection: LockedModelSelection): String? = when {
        selection.kind == ComparisonModelKind.SCRIPTED -> null
        config(selection.kind) == null -> "Live model unavailable. Configure the endpoint, model and credential provider."
        credentialProvider == null -> "Live model unavailable. Supply a secure per-request credential provider."
        selection != this.selection(selection.kind, allowImages = selection.supportsImages) ->
            "The original Live model configuration is unavailable."
        else -> null
    }

    @Synchronized
    fun models(): Map<String, () -> ModelClient> = buildMap {
        for (kind in listOf(ComparisonModelKind.LIVE_OPENAI, ComparisonModelKind.LIVE_ANTHROPIC)) {
            val locked = selection(kind)
            if (unavailableReason(locked) == null) put(locked.modelClientId, factory(locked))
        }
    }

    fun createClient(selection: LockedModelSelection): ModelClient = factory(selection)()

    @Synchronized
    internal fun factory(selection: LockedModelSelection): () -> ModelClient {
        val unavailable = unavailableReason(selection)
        if (unavailable != null) {
            return { ToolModelClient { _, _ -> throw LiveUnavailableException(unavailable) } }
        }
        val credential = checkNotNull(credentialProvider)
        val config = checkNotNull(config(selection.kind))
        return when (selection.kind) {
            ComparisonModelKind.LIVE_OPENAI -> ({
                OpenAiModelClient(config.endpoint, config.modelId, config.contextWindowTokens, selection.supportsImages) {
                    credential()
                }
            })
            ComparisonModelKind.LIVE_ANTHROPIC -> ({
                AnthropicModelClient(
                    AnthropicSettings(
                        model = config.modelId,
                        contextWindowTokens = config.contextWindowTokens,
                        maxOutputTokens = config.maxOutputTokens,
                        supportsImages = selection.supportsImages,
                        baseUrl = config.endpoint,
                    ),
                ) { AnthropicCredential.ApiKey(credential()) }
            })
            ComparisonModelKind.SCRIPTED -> error("Scripted selection has no Live client")
        }
    }
}

class LiveUnavailableException(message: String) : Exception(message)
