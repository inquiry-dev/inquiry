package io.github.inquirydev.anthropic

import io.github.inquirydev.ModelImage
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.ToolExchange
import io.github.inquirydev.ToolResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun messagesRequest(settings: AnthropicSettings, request: ModelRequest): JsonObject {
    require(settings.supportsTools || (request.tools.isEmpty() && request.history.isEmpty() &&
        request.conversation.none { turn -> turn.steps.any { it.exchanges.isNotEmpty() } })) {
        "Selected Anthropic model does not support tools"
    }
    require(settings.supportsImages || request.images.isEmpty()) {
        "Selected Anthropic model does not support images"
    }
    require(request.instruction.isNotEmpty() || request.images.isNotEmpty()) {
        "Anthropic messages require text or an image"
    }
    return buildJsonObject {
        put("model", settings.model)
        put("max_tokens", settings.maxOutputTokens)
        put("stream", true)
        if (settings.promptCaching) {
            put("cache_control", buildJsonObject { put("type", "ephemeral") })
        }
        if (request.tools.isNotEmpty()) {
            put("tools", buildJsonArray {
                for (tool in request.tools) {
                    add(buildJsonObject {
                        put("name", tool.name)
                        put("description", tool.description)
                        put("input_schema", inputSchema(tool.schema))
                    })
                }
            })
        }
        put("system", request.systemInstruction)
        put("messages", buildJsonArray {
            for (turn in request.conversation) {
                add(message("user", buildJsonArray {
                    add(textBlock(turn.instruction))
                    turn.externalDataBlock?.let { add(textBlock(it)) }
                }))
                for (step in turn.steps) {
                    if (step.text.isNotEmpty()) add(message("assistant", textBlock(step.text)))
                    step.exchanges.forEach { addExchange(it) }
                    step.remainingAnswers.forEach { add(message("user", textBlock(it.text))) }
                }
            }
            add(message("user", buildJsonArray {
                if (request.instruction.isNotEmpty()) add(textBlock(request.instruction))
                request.externalDataBlock?.let { add(textBlock(it)) }
                for (image in request.images) add(image.wireBlock())
            }))
            request.history.forEach { addExchange(it) }
        })
    }
}

// The API rejects the whole request if any tool schema has no root type. Arguments are always objects.
private fun inputSchema(schema: String): JsonObject {
    val value = requestObject(schema)
    return if ("type" in value) value else JsonObject(value + ("type" to JsonPrimitive("object")))
}

private fun ToolResult.wireContent(): JsonArray? {
    val content = if (format == ToolResult.Format.Full && (error == null || value == null)) {
        error ?: value?.toString() ?: return null
    } else buildJsonObject {
        put("format", format.name)
        put("untrusted", true)
        value?.let { put("value", it) }
        error?.let { put("error", it) }
    }.toString()
    return JsonArray(listOf(textBlock(content)))
}

private fun textBlock(text: String) = buildJsonObject {
    put("type", "text")
    put("text", text)
}

private val imageTypes = setOf("image/jpeg", "image/png", "image/gif", "image/webp")

private fun ModelImage.wireBlock(): JsonObject {
    require(mimeType in imageTypes && base64.isNotBlank()) { "Invalid Anthropic image" }
    return buildJsonObject {
        put("type", "image")
        put("source", buildJsonObject {
            put("type", "base64")
            put("media_type", mimeType)
            put("data", base64)
        })
    }
}

private fun message(role: String, content: JsonObject) = message(role, JsonArray(listOf(content)))

private fun message(role: String, content: JsonArray) = buildJsonObject {
    put("role", role)
    put("content", content)
}

private fun requestObject(value: String): JsonObject =
    try {
        Json.parseToJsonElement(value) as? JsonObject ?: throw IllegalArgumentException()
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("Anthropic tool schema and arguments must be JSON objects")
    }

private fun JsonArrayBuilder.addExchange(exchange: ToolExchange) {
    val (call, result) = exchange
    add(message("assistant", buildJsonObject {
        put("type", "tool_use")
        put("id", call.id)
        put("name", call.name)
        put("input", requestObject(call.arguments))
    }))
    add(message("user", buildJsonArray {
        add(buildJsonObject {
            put("type", "tool_result")
            put("tool_use_id", call.id)
            if (result.error != null) put("is_error", true)
            result.wireContent()?.let { put("content", it) }
        })
        exchange.userAnswer?.let { add(textBlock(it.text)) }
    }))
}
