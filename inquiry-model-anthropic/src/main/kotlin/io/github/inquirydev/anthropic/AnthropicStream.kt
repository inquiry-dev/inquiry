package io.github.inquirydev.anthropic

import io.github.inquirydev.ModelOutput
import io.github.inquirydev.PartialModelResponseException
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import java.io.BufferedReader
import java.io.IOException
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

private typealias Reason = AnthropicModelException.Reason

internal class AnthropicStream(
    private val retryAfterMillis: Long?,
    private val emit: suspend (ModelOutput) -> Unit,
) {
    private var started = false
    private var sawContent = false
    private var openBlock: Block? = null
    private var nextIndex = 0L
    private val toolIds = mutableSetOf<String>()
    private val pending = mutableListOf<ModelOutput>()
    private var stopReason: String? = null
    private var inputTokens: Long? = null
    private var outputTokens: Long? = null
    private var cacheCreationTokens = 0L
    private var cacheReadTokens = 0L

    suspend fun read(reader: BufferedReader): TokenUsage {
        val events = ServerSentEvents(reader)
        return try {
            readMessage(events)
        } catch (retry: RetryableFailure) {
            // message_start can spend the Task's budget before the first content block.
            partial(reportedUsage() ?: throw retry, retry.retryAfterMillis)
        } catch (_: InvalidStream) {
            fail(Reason.Protocol, events.contentEvent)
        }
    }

    private suspend fun readMessage(events: ServerSentEvents): TokenUsage {
        while (true) {
            currentCoroutineContext().ensureActive()
            val event = try {
                events.next()
            } catch (_: CharacterCodingException) {
                protocolError()
            } catch (_: IOException) {
                null
            }
            currentCoroutineContext().ensureActive()
            if (event == null) fail(Reason.Connection, events.incompleteEvent)
            val data = parseObject(event)
            when (data.string("type")) {
                "message_start" -> {
                    verify(!started)
                    started = true
                    val message = data.obj("message")
                    if ("content" in message) {
                        val content = message["content"] as? JsonArray ?: protocolError()
                        sawContent = content.isNotEmpty()
                        verify(!sawContent)
                    }
                    updateUsage(message.obj("usage"))
                }
                "content_block_start" -> {
                    verify(started && openBlock == null && stopReason == null)
                    verify(data.count("index") == nextIndex)
                    val block = data.obj("content_block")
                    openBlock = when (block.string("type")) {
                        "text" -> Block.Text(nextIndex).also { text(block.string("text")) }
                        "tool_use" -> {
                            sawContent = true
                            Block.Tool(nextIndex, block.string("id"), block.string("name"), block.obj("input"))
                        }
                        // Compatible endpoints can stream reasoning even when we did not request it.
                        // Track the block boundaries without exposing or replaying its contents.
                        "thinking" -> {
                            block.string("thinking")
                            sawContent = true
                            Block.Thinking(nextIndex)
                        }
                        "redacted_thinking" -> {
                            block.string("data")
                            sawContent = true
                            Block.RedactedThinking(nextIndex)
                        }
                        else -> protocolError()
                    }
                    nextIndex++
                }
                "content_block_delta" -> {
                    val delta = data.obj("delta")
                    when (val block = blockAt(data)) {
                        is Block.Text -> {
                            verify(delta.string("type") == "text_delta")
                            text(delta.string("text"))
                        }
                        is Block.Tool -> {
                            verify(delta.string("type") == "input_json_delta")
                            block.arguments.append(delta.string("partial_json"))
                        }
                        is Block.Thinking -> when (delta.string("type")) {
                            "thinking_delta" -> delta.string("thinking")
                            "signature_delta" -> delta.string("signature")
                            else -> protocolError()
                        }
                        is Block.RedactedThinking -> protocolError()
                    }
                }
                "content_block_stop" -> {
                    val block = blockAt(data)
                    if (block is Block.Tool) {
                        verify(block.name.isNotBlank() && block.id.isNotBlank() && toolIds.add(block.id))
                        val arguments = if (block.arguments.isEmpty()) block.initialInput.toString() else {
                            verify(block.initialInput.isEmpty())
                            block.arguments.toString()
                        }
                        pending.add(ModelOutput.Call(ToolCall(block.id, block.name, arguments)))
                    }
                    openBlock = null
                }
                "message_delta" -> {
                    verify(started && openBlock == null)
                    updateUsage(data.obj("usage"))
                    data.obj("delta").optionalString("stop_reason")?.let {
                        verify(stopReason == null || stopReason == it)
                        stopReason = it
                    }
                }
                "message_stop" -> return finish()
                "error" -> streamError(data.obj("error"))
            }
        }
    }

    private suspend fun text(text: String) {
        if (text.isEmpty()) return
        sawContent = true
        val output = ModelOutput.Text(text)
        // Keep the output order after a tool call while waiting for the complete response.
        if (pending.isEmpty()) emit(output) else pending.add(output)
    }

    private fun fail(reason: Reason, incompleteContent: Boolean): Nothing {
        if (sawContent || truncation != null) partial()
        if (incompleteContent) partial(retryAfter = retryAfterMillis)
        val sanitized = AnthropicModelException(reason)
        if (reason == Reason.Connection) throw RetryableFailure(sanitized, retryAfterMillis)
        throw sanitized
    }

    private fun streamError(error: JsonObject): Nothing {
        val status = when (error.string("type")) {
            "invalid_request_error" -> 400
            "authentication_error" -> 401
            "billing_error" -> 402
            "permission_error" -> 403
            "not_found_error" -> 404
            "request_too_large" -> 413
            "rate_limit_error" -> 429
            "api_error" -> 500
            "timeout_error" -> 504
            "overloaded_error" -> 529
            else -> throw AnthropicModelException(Reason.Protocol)
        }
        if (sawContent && retryableStatus(status)) partial()
        httpFailure(status, retryAfterMillis)
    }

    private fun blockAt(data: JsonObject): Block =
        openBlock?.takeIf { it.index == data.count("index") } ?: protocolError()

    private fun updateUsage(usage: JsonObject) {
        usage.optionalCount("input_tokens")?.let { inputTokens = it }
        usage.optionalCount("output_tokens")?.let { outputTokens = it }
        usage.optionalCount("cache_creation_input_tokens")?.let { cacheCreationTokens = it }
        usage.optionalCount("cache_read_input_tokens")?.let { cacheReadTokens = it }
    }

    fun reportedUsage(): TokenUsage? {
        if (inputTokens == null && outputTokens == null && cacheCreationTokens == 0L && cacheReadTokens == 0L) return null
        val input = inputTokens ?: 0L
        if (input > Long.MAX_VALUE - cacheCreationTokens ||
            input + cacheCreationTokens > Long.MAX_VALUE - cacheReadTokens
        ) throw AnthropicModelException(Reason.Protocol)
        return TokenUsage(input + cacheCreationTokens + cacheReadTokens, outputTokens ?: 0L)
    }

    private val truncation: PartialModelResponseException.Reason?
        get() = when (stopReason) {
            "max_tokens" -> PartialModelResponseException.Reason.OutputLimit
            "model_context_window_exceeded" -> PartialModelResponseException.Reason.ContextLimit
            else -> null
        }

    private fun partial(usage: TokenUsage? = reportedUsage(), retryAfter: Long? = null): Nothing =
        throw PartialModelResponseException(
            usage, truncation ?: PartialModelResponseException.Reason.Incomplete, retryAfter,
        )

    private suspend fun finish(): TokenUsage {
        verify(started && openBlock == null)
        if (truncation != null) partial()
        verify(stopReason in setOf("end_turn", "stop_sequence", "refusal", "tool_use"))
        verify(toolIds.isNotEmpty() == (stopReason == "tool_use"))
        verify(inputTokens != null && outputTokens != null)
        val usage = reportedUsage() ?: protocolError()
        // The stop reason and final usage follow the tool blocks. Validate the whole batch before emitting any call.
        for (entry in pending) {
            if (entry !is ModelOutput.Call) continue
            try {
                entry.call.parseArguments()
            } catch (_: SerializationException) {
                protocolError()
            } catch (_: IllegalArgumentException) {
                throw AnthropicModelException(Reason.Protocol)
            }
        }
        for (entry in pending) {
            currentCoroutineContext().ensureActive()
            emit(entry)
        }
        return usage
    }

    private sealed interface Block {
        val index: Long

        class Text(override val index: Long) : Block
        class Thinking(override val index: Long) : Block
        class RedactedThinking(override val index: Long) : Block

        class Tool(
            override val index: Long,
            val id: String,
            val name: String,
            val initialInput: JsonObject,
        ) : Block {
            val arguments = StringBuilder()
        }
    }
}

private class ServerSentEvents(private val reader: BufferedReader) {
    var contentEvent = false
        private set
    var incompleteEvent = false
        private set

    fun next(): String? {
        contentEvent = false
        incompleteEvent = false
        var hasData = false
        val data = mutableListOf<String>()
        while (true) {
            val line = reader.readLine() ?: return null
            if (line.isEmpty()) {
                if (data.isNotEmpty()) return data.joinToString("\n")
                contentEvent = false
                incompleteEvent = false
                continue
            }
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (line.substringBefore(':')) {
                "event" -> contentEvent = value.startsWith("content_block_")
                "data" -> {
                    data.add(value)
                    hasData = hasData || value.isNotEmpty()
                }
            }
            // A cut-off event with a payload may have started carrying model content.
            incompleteEvent = contentEvent || hasData
        }
    }
}

private fun parseObject(text: String): JsonObject =
    try {
        Json.parseToJsonElement(text) as? JsonObject ?: protocolError()
    } catch (_: IllegalArgumentException) {
        protocolError()
    }

private fun JsonObject.obj(key: String) = this[key] as? JsonObject ?: protocolError()

private fun JsonObject.string(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: protocolError()

private fun JsonObject.count(key: String): Long =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
        ?: protocolError()

private fun JsonObject.optionalString(key: String): String? =
    if (this[key] == null || this[key] == JsonNull) null else string(key)

private fun JsonObject.optionalCount(key: String): Long? =
    if (this[key] == null || this[key] == JsonNull) null else count(key)

private fun verify(condition: Boolean) {
    if (!condition) protocolError()
}

private class InvalidStream : Exception()

private fun protocolError(): Nothing = throw InvalidStream()
