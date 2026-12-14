package io.github.inquirydev

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class LogisticsActorHandoffTest {
    @Test fun executedSensitiveResultAfterHandoffReportsActedUnknownForegroundAndNoTree() {
        val observation = buildJsonObject {
            put("status", "waiting_for_user")
            put("reason", "protected_input")
            put("executed", true)
            put("launched", false)
            put("foreground", "dev.inquiry.logistics")
            put("action", "TYPE")
        }
        val result = afterHandoffEffectResult(observation, executed = true)
        assertEquals("acted", result["status"]!!.jsonPrimitive.content)
        assertEquals("unknown", result["foreground"]!!.jsonPrimitive.content)
        assertEquals("completed", result["handoff"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(null as String?), result["tree"])
        assertEquals("protected_input", result["reason"]!!.jsonPrimitive.content)
        assertEquals("true", result["executed"]!!.jsonPrimitive.content)
    }

    @Test fun launchedOpenAppAfterHandoffDoesNotClaimActedOrKnownForeground() {
        val observation = buildJsonObject {
            put("status", "waiting_for_user")
            put("reason", "ui_operation_paused")
            put("executed", false)
            put("launched", true)
            put("foreground", "unknown")
            put("action", "OPEN_APP")
        }
        val result = afterHandoffEffectResult(observation, executed = false)
        assertEquals("waiting_for_user", result["status"]!!.jsonPrimitive.content)
        assertEquals("unknown", result["foreground"]!!.jsonPrimitive.content)
        assertEquals("completed", result["handoff"]!!.jsonPrimitive.content)
        assertEquals("true", result["launched"]!!.jsonPrimitive.content)
        // JsonPrimitive(null as String?) encodes as JSON null, not a guessed tree.
        assertEquals(JsonPrimitive(null as String?), result["tree"])
    }
}
