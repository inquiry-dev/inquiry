package io.github.inquirydev.openai

import io.github.inquirydev.ModelOutput
import io.github.inquirydev.PartialModelResponseException
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okio.BufferedSource

internal class ChatReply(
    private val offeredTools: Boolean,
    private val emit: suspend (ModelOutput) -> Unit,
) {
    private val tools = sortedMapOf<Int, ToolFragments>()
    private var started = false
    private var finish: String? = null
    private var usage: TokenUsage? = null

    suspend fun read(source: BufferedSource, streaming: Boolean): TokenUsage {
        val finalText = if (streaming) {
            readEvents(source)
            ""
        } else {
            val body = try {
                source.readUtf8()
            } catch (_: IOException) {
                interrupted(source.buffer.size > 0)
            }
            if (body.isEmpty()) interrupted()
            accept(body, streaming = false)
        }
        val calls = when (finish) {
            "tool_calls" -> {
                if (tools.isEmpty()) invalidReply("Model ended a tool response without calls")
                completeCalls()
            }
            "stop" -> {
                if (tools.isNotEmpty()) throw PartialModelResponseException()
                emptyList()
            }
            "length" -> throw PartialModelResponseException()
            null -> {
                if (started) throw PartialModelResponseException()
                invalidReply("Missing model finish reason")
            }
            else -> invalidReply("Model response did not finish normally")
        }
        val totals = usage ?: invalidReply("Model response did not include token usage")
        if (finalText.isNotEmpty()) emit(ModelOutput.Text(finalText))
        for (call in calls) emit(ModelOutput.Call(call))
        return totals
    }

    private suspend fun readEvents(source: BufferedSource) {
        val data = mutableListOf<String>()
        var firstLine = true
        while (true) {
            val rawLine = try {
                source.readUtf8LineStrict()
            } catch (_: IOException) {
                interrupted(data.isNotEmpty() || source.buffer.size > 0)
            }
            val line = if (firstLine) rawLine.removePrefix("\uFEFF") else rawLine
            firstLine = false
            if (line.isEmpty() && data.isNotEmpty()) {
                val frame = data.joinToString("\n")
                data.clear()
                if (frame == "[DONE]") return
                val text = accept(frame, streaming = true)
                if (text.isNotEmpty()) emit(ModelOutput.Text(text))
            } else if (line == "data" || line.startsWith("data:")) {
                data += line.substringAfter(':', "").removePrefix(" ")
            }
        }
    }

    private fun accept(text: String, streaming: Boolean): String {
        val frame = try {
            wireJson.decodeFromString<Completion>(text)
        } catch (_: IllegalArgumentException) {
            if (started) throw PartialModelResponseException()
            invalidReply("Invalid model response")
        }
        if (frame.error != null) invalidReply("Model endpoint reported an error")
        frame.usage?.let {
            if (it.input < 0 || it.output < 0) invalidReply("Invalid token usage")
            usage = TokenUsage(it.input, it.output)
        }
        if (frame.choices.isEmpty()) return ""
        if (frame.choices.size != 1 || frame.choices.single().index != 0 || finish != null) {
            invalidReply("Unexpected model response choices")
        }
        val choice = frame.choices.single()
        finish = choice.finish
        val message = if (streaming) choice.delta else choice.message
        if (message == null) return ""
        if (message.legacyCall != null) invalidReply("Unsupported model function call format")

        val content = message.content.orEmpty() + message.refusal.orEmpty()
        val calls = message.tools.orEmpty()
        if (content.isNotEmpty() || calls.isNotEmpty()) started = true
        if (calls.isNotEmpty() && !offeredTools) invalidReply("Model returned a tool call without offered tools")
        for ((position, tool) in calls.withIndex()) {
            val index = if (streaming) tool.index ?: invalidReply("Missing tool call index") else position
            if (index < 0 || (tool.type != null && tool.type != "function")) {
                invalidReply("Invalid model tool call")
            }
            tools.getOrPut(index) { ToolFragments() }.append(tool)
        }
        return content
    }

    private fun completeCalls(): List<ToolCall> {
        val ids = mutableSetOf<String>()
        return tools.entries.mapIndexed { position, (index, fragments) ->
            val call = fragments.complete()
            if (index != position || !ids.add(call.id)) invalidReply("Invalid model tool call sequence")
            call
        }
    }

    private suspend fun interrupted(pendingData: Boolean = false): Nothing {
        currentCoroutineContext().ensureActive()
        if (started || pendingData) throw PartialModelResponseException()
        throw RetryRequest(connectionFailure())
    }
}

private class ToolFragments {
    private var id: String? = null
    private val name = StringBuilder()
    private val arguments = StringBuilder()

    fun append(tool: WireTool) {
        tool.id?.takeIf { it.isNotEmpty() }?.let {
            if (id != null && id != it) invalidReply("Conflicting model tool call IDs")
            id = it
        }
        tool.function?.name?.let { name.append(it) }
        tool.function?.arguments?.let { arguments.append(it) }
    }

    fun complete(): ToolCall {
        val callId = id?.takeIf { it.isNotBlank() } ?: throw PartialModelResponseException()
        if (name.isBlank()) throw PartialModelResponseException()
        val rawArguments = arguments.toString()
        val parsed = try {
            Json.parseToJsonElement(rawArguments)
        } catch (_: IllegalArgumentException) {
            throw PartialModelResponseException()
        }
        if (parsed !is JsonObject) invalidReply("Model tool arguments must be a JSON object")
        if (!rawArguments.hasValidJsonTokens()) invalidReply("Invalid JSON in model tool arguments")
        return ToolCall(callId, name.toString(), rawArguments)
    }
}

private const val jsonSeparators = " \t\r\n{}[],:"
private val jsonLiteral = Regex("""(?:true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)""")

// The JSON tree parser checks structure but also accepts unquoted words as values.
private fun String.hasValidJsonTokens(): Boolean {
    var position = 0
    while (position < length) {
        val first = this[position++]
        when {
            first in jsonSeparators -> Unit
            first == '"' -> {
                while (position < length) {
                    val char = this[position++]
                    if (char == '"') break
                    if (char < ' ') return false
                    if (char == '\\') position++
                }
            }
            else -> {
                val start = position - 1
                while (position < length && this[position] !in jsonSeparators) position++
                if (!jsonLiteral.matches(substring(start, position))) return false
            }
        }
    }
    return true
}

private val wireJson = Json { ignoreUnknownKeys = true }

private fun invalidReply(message: String): Nothing = throw OpenAiModelException(message)

@Serializable
private data class Completion(
    val choices: List<Choice> = emptyList(),
    val usage: WireUsage? = null,
    val error: JsonElement? = null,
)

@Serializable
private data class Choice(
    val index: Int = 0,
    val delta: WireMessage? = null,
    val message: WireMessage? = null,
    @SerialName("finish_reason") val finish: String? = null,
)

@Serializable
private data class WireMessage(
    val content: String? = null,
    val refusal: String? = null,
    @SerialName("tool_calls") val tools: List<WireTool>? = null,
    @SerialName("function_call") val legacyCall: JsonElement? = null,
)

@Serializable
private data class WireTool(
    val index: Int? = null,
    val id: String? = null,
    val type: String? = null,
    val function: WireFunction? = null,
)

@Serializable
private data class WireFunction(
    val name: String? = null,
    val arguments: String? = null,
)

@Serializable
private data class WireUsage(
    @SerialName("prompt_tokens") val input: Long,
    @SerialName("completion_tokens") val output: Long,
)
