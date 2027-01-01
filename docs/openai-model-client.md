# OpenAI-compatible Model Client

Add the Android library to a Host App with minSdk 26 or later. The library uses the same version as Inquiry Core. It brings in Core and OkHttp and declares the Android `INTERNET` permission.

```kotlin
dependencies {
    implementation(platform("io.github.inquiry-dev:inquiry-bom:0.1.0-local"))
    implementation("io.github.inquiry-dev:inquiry-model-openai")
}
```

Register the client under an ID that Tasks can select. Supply the endpoint's base URL, which includes any version or proxy path before `/chat/completions`. Use your model's documented context window and declare image support when the selected model accepts image input. The model and endpoint must support function tools. [Chat Completions wire format](https://developers.openai.com/api/reference/resources/chat)

```kotlin
import io.github.inquirydev.Inquiry
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.openai.OpenAiModelClient

val inquiry = Inquiry(mapOf("note-search-model" to {
    OpenAiModelClient(
        baseUrl = settings.modelBaseUrl,
        model = settings.modelName,
        contextWindowTokens = settings.contextWindow,
        supportsImages = settings.acceptsImages,
    ) {
        credentialProvider.fetchShortLivedToken()
    }
}))

// Register your note search with inquiry.tools before submitting the Task.
val task = inquiry.submit(TaskRequest("Find this week's meeting notes", "note-search-model"))
// Collect task.observe() for progress, and call task.awaitResult() for the terminal result.
```

The credential function is called before every HTTP attempt, including retries. It returns the token for the `Authorization: Bearer` header. Use HTTPS for credentials and Task data. Each step sends the Task instruction, tool definitions, tool results in the model history, and any images supplied in the model request to the configured endpoint.

When the model asks a question, Inquiry sends a tool acknowledgment followed by the direct User answer in its own user message. Host Tool results stay in tool messages marked as untrusted data.

Streaming is enabled by default and expects an SSE Chat Completions response that includes token usage. Set `streaming = false` for a JSON response with usage. The client emits the complete text as a single delta in that mode. For either mode, a tool call is delivered after the response finishes and all its arguments have been validated.

The client makes up to two retries for connection failures before any model content or usage, HTTP 429, and HTTP 5xx. It honors `Retry-After` in seconds or as an HTTP date. If the requested delay exceeds 30 seconds, the request ends with the failure. For a terminal HTTP failure, `OpenAiModelException.statusCode` supplies the status code.

If a stream disconnects after reporting usage but before content arrives, the Harness checks the Task limits with that usage included. It waits at least as long as `Retry-After` requests and declines waits over 30 seconds.

A terminal response such as `content_filter` fails the Task immediately. `OpenAiModelException.usage` and the failed model Trace span retain any reported token counts.

A `length` finish or a stream interrupted after text or tool fragments raises `PartialModelResponseException`. The Harness discards the partial response, records any reported usage on the attempt's Trace span and counts it toward the Task token limit. It retries the whole model step up to three times within the remaining Task limits. Completed tool results and direct answers stay in the history.

The verified endpoint is the test suite's loopback HTTP server at `127.0.0.1` on an ephemeral port, serving `/test/v1/chat/completions`. It exercises both response modes with synthetic credentials.
