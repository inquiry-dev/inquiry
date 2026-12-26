# Anthropic Model Client

Add the optional Android AAR alongside the [Inquiry BOM and Gradle plugin](android-gradle.md#add-inquiry-to-a-host-app):

```kotlin
implementation("io.github.inquiry-dev:inquiry-model-anthropic")
```

The AAR supports Android API 26 and later. It depends on `inquiry-core`, uses the Android platform HTTP client, and contributes the `INTERNET` permission. Model requests send the instruction, tool definitions and results, and any supplied images to the configured endpoint.

Register a factory under a stable ID. Use your model's context limit and output limit, and set the capability flags for the model and endpoint you deploy.

```kotlin
import io.github.inquirydev.Inquiry
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.anthropic.AnthropicCredential
import io.github.inquirydev.anthropic.AnthropicModelClient
import io.github.inquirydev.anthropic.AnthropicSettings

val inquiry = Inquiry(mapOf("claude" to {
    AnthropicModelClient(
        AnthropicSettings(
            model = modelId,
            contextWindowTokens = modelContextTokens,
            maxOutputTokens = 4096,
            baseUrl = httpsProxyBaseUrl,
        ),
    ) {
        AnthropicCredential.BearerToken(fetchShortLivedToken())
    }
}))
notes.register(inquiry)
val task = inquiry.submit(TaskRequest("Find this week's meeting notes", "claude"))
```

The client appends `/v1/messages` to the base URL, which defaults to `https://api.anthropic.com`. It gets a credential before each HTTP attempt. Use `ApiKey` for a runtime-provided API key or `BearerToken` for an endpoint that accepts bearer authentication. Keep long-lived developer keys out of the app. `AnthropicModelException` exposes the failure category, HTTP status when available and any reported usage. A terminal stream error fails the Task immediately. Its model Trace span retains the usage.

Prompt caching is enabled by default. Set `promptCaching = false` to omit the Messages API cache setting. Returned `TokenUsage.inputTokens` includes regular input, cache reads, and cache writes. Inquiry counts the latest reported usage once per attempt, including partial responses. [Anthropic prompt caching](https://platform.claude.com/docs/en/build-with-claude/prompt-caching)

The client exposes `supportsImages` and `contextWindowTokens` through `ToolModelClient`. Pass base64 JPEG, PNG, GIF, or WebP images through `ModelRequest.images`. Unsupported image and tool requests fail before credential lookup. Anthropic enforces the actual token limit on the request. [Anthropic vision](https://platform.claude.com/docs/en/build-with-claude/vision)

Direct replies to the built-in User Question follow the tool acknowledgment as user text. [Anthropic tool results](https://platform.claude.com/docs/en/agents-and-tools/tool-use/handle-tool-calls)

The client streams text and releases tool calls only after a complete response. Before model content or usage arrives, it retries eligible connection failures, HTTP 429 and 5xx responses up to twice. A response with `x-should-retry: false` ends the HTTP attempt immediately. The client honors `Retry-After` up to a 30-second wait per retry and returns the error when the server requests more time. Without that header, retries wait 250 ms and 500 ms. [Anthropic streaming](https://platform.claude.com/docs/en/build-with-claude/streaming), [Anthropic errors and retries](https://platform.claude.com/docs/en/api/errors)

An interruption after content or usage arrives raises `PartialModelResponseException`. If `message_start` reports usage before the first content block, the Harness counts it against the Task limits before retrying a connection failure or eligible stream error. It waits at least as long as `Retry-After` requests and declines waits over 30 seconds.

The stop reasons `max_tokens` and `model_context_window_exceeded` raise `PartialModelResponseException` with reason `OutputLimit` and `ContextLimit` respectively, even when the stream ends cleanly. The Harness discards partial text and calls, records available usage on the attempt's Trace span and checks the Task limits before retrying the whole step up to three times.

The verification suite uses a controlled loopback Messages endpoint with fixture credentials. It checks text and tool streaming, Inquiry's note-search round trip, usage, caching, image payloads, credential rotation, and retry behavior. The release AAR and an API 26 Android build consuming the local Maven publication are checked separately. Live Anthropic accounts and Android device networking require separate verification.
