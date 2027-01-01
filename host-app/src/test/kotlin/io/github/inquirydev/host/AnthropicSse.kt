package io.github.inquirydev.host

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Builds complete Messages API events for the loopback wiring tests. */
internal object AnthropicSse {
    fun toolUse(name: String, arguments: String, id: String = "call-$name"): String =
        response("tool_use", buildJsonObject {
            put("type", "tool_use")
            put("id", id)
            put("name", name)
            putJsonObject("input") {}
        }, buildJsonObject {
            put("type", "input_json_delta")
            put("partial_json", arguments)
        })

    fun text(reply: String): String =
        response("end_turn", buildJsonObject {
            put("type", "text")
            put("text", "")
        }, buildJsonObject {
            put("type", "text_delta")
            put("text", reply)
        })

    private fun response(stopReason: String, block: JsonObject, delta: JsonObject): String = buildString {
        append(event("message_start") {
            putJsonObject("message") {
                put("id", "msg_fixture")
                put("type", "message")
                put("role", "assistant")
                put("model", "fixture-model")
                putJsonArray("content") {}
                putJsonObject("usage") {
                    put("input_tokens", 10)
                    put("output_tokens", 1)
                }
            }
        })
        append(event("content_block_start") {
            put("index", 0)
            put("content_block", block)
        })
        append(event("content_block_delta") {
            put("index", 0)
            put("delta", delta)
        })
        append(event("content_block_stop") { put("index", 0) })
        append(event("message_delta") {
            putJsonObject("delta") { put("stop_reason", stopReason) }
            putJsonObject("usage") { put("output_tokens", 2) }
        })
        append(event("message_stop") {})
    }

    private fun event(type: String, fields: JsonObjectBuilder.() -> Unit): String {
        val payload = buildJsonObject {
            put("type", type)
            fields()
        }
        return "event: $type\ndata: $payload\n\n"
    }
}
