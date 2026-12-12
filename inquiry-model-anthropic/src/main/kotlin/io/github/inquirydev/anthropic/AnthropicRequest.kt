package io.github.inquirydev.anthropic

import io.github.inquirydev.ModelImage
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.ToolResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun messagesRequest(settings: AnthropicSettings, request: ModelRequest): JsonObject {
    require(settings.supportsTools || (request.tools.isEmpty() && request.history.isEmpty())) {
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
                        put("input_schema", requestObject(tool.schema))
                    })
                }
            })
        }
        put("messages", buildJsonArray {
            add(message("user", buildJsonArray {
                if (request.instruction.isNotEmpty()) add(textBlock(request.instruction))
                for (image in request.images) add(image.wireBlock())
            }))
            for (exchange in request.history) {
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
        })
    }
}

private fun ToolResult.wireContent(): JsonArray? {
    val content = error ?: value?.toString() ?: return null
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
