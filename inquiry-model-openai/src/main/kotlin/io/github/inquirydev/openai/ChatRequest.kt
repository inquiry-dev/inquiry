package io.github.inquirydev.openai

import io.github.inquirydev.ModelRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

private val imageMediaType = Regex("image/[A-Za-z0-9.+-]+")

internal fun ModelRequest.toChatBody(model: String, streaming: Boolean): String = buildJsonObject {
    put("model", model)
    put("stream", streaming)
    if (streaming) putJsonObject("stream_options") { put("include_usage", true) }
    putJsonArray("messages") {
        addJsonObject {
            put("role", "user")
            if (images.isEmpty()) {
                put("content", instruction)
            } else {
                putJsonArray("content") {
                    addJsonObject {
                        put("type", "text")
                        put("text", instruction)
                    }
                    for (image in images) {
                        require(imageMediaType.matches(image.mimeType) && image.base64.isNotBlank()) {
                            "Expected a MIME type and base64 data for each image"
                        }
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", "data:${image.mimeType};base64,${image.base64}")
                            }
                        }
                    }
                }
            }
        }
        for ((call, result, answer) in history) {
            addJsonObject {
                put("role", "assistant")
                putJsonArray("tool_calls") {
                    addJsonObject {
                        put("id", call.id)
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", call.name)
                            put("arguments", call.arguments)
                        }
                    }
                }
            }
            addJsonObject {
                put("role", "tool")
                put("tool_call_id", call.id)
                put("content", buildJsonObject {
                    put("untrusted", result.untrusted)
                    put("value", result.value ?: JsonNull)
                    result.error?.let { put("error", JsonPrimitive(it)) }
                }.toString())
            }
            if (answer != null) {
                addJsonObject {
                    put("role", "user")
                    put("content", answer.text)
                }
            }
        }
    }
    if (tools.isNotEmpty()) {
        putJsonArray("tools") {
            for (tool in tools) {
                val schema = Json.parseToJsonElement(tool.schema)
                require(schema is JsonObject) { "Tool schema must be a JSON object" }
                addJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", tool.name)
                        put("description", tool.description)
                        put("parameters", schema)
                    }
                }
            }
        }
    }
}.toString()
