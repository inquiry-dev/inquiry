package io.github.inquirydev

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        // The explicit handoff completed and the screen was verified safe, so the
        // result must not still claim waiting_for_user: consumers treat that as a
        // terminal pause. It is likewise never "acted" (nothing executed) and the
        // foreground stays unknown with no guessed tree; a fresh read supplies both.
        assertEquals("observed", result["status"]!!.jsonPrimitive.content)
        assertEquals("unknown", result["foreground"]!!.jsonPrimitive.content)
        assertEquals("completed", result["handoff"]!!.jsonPrimitive.content)
        assertEquals("true", result["launched"]!!.jsonPrimitive.content)
        assertEquals("false", result["executed"]!!.jsonPrimitive.content)
        // JsonPrimitive(null as String?) encodes as JSON null, not a guessed tree.
        assertEquals(JsonPrimitive(null as String?), result["tree"])
    }

    @Test fun freshSafeReadAfterLaunchedHandoffCarriesTreeForegroundAndLaunchFlags() {
        val observation = buildJsonObject {
            put("status", "waiting_for_user")
            put("executed", false)
            put("launched", true)
            put("foreground", "unknown")
            put("action", "OPEN_APP")
        }
        val fresh = buildJsonObject {
            put("status", "observed")
            put("foreground", "dev.inquiry.logistics")
            put("tree", "Inquiry Logistics (dev.inquiry.logistics)\n1 Heading: Inquiry Logistics [enabled]")
            put("app", "dev.inquiry.logistics")
        }
        val result = afterHandoffLaunchedResult(observation, fresh)
        assertEquals("observed", result["status"]!!.jsonPrimitive.content)
        assertEquals("dev.inquiry.logistics", result["foreground"]!!.jsonPrimitive.content)
        assertTrue(result["tree"]!!.jsonPrimitive.content.contains("Browse orders") ||
            result["tree"]!!.jsonPrimitive.content.contains("Inquiry Logistics"))
        assertEquals("true", result["launched"]!!.jsonPrimitive.content)
        assertEquals("false", result["executed"]!!.jsonPrimitive.content)
        assertEquals("completed", result["handoff"]!!.jsonPrimitive.content)
        assertEquals("OPEN_APP", result["action"]!!.jsonPrimitive.content)
    }

    @Test fun executedButNotAcceptedAfterHandoffIsNeverReportedAsActed() {
        val observation = buildJsonObject {
            put("status", "waiting_for_user")
            put("reason", "protected_input")
            put("accepted", false)
            put("executed", true)
            put("launched", true)
            put("foreground", "dev.inquiry.logistics")
            put("action", "OPEN_APP")
        }
        val result = afterHandoffEffectResult(observation, executed = true)
        assertEquals("action_failed", result["status"]!!.jsonPrimitive.content)
        assertEquals("true", result["launched"]!!.jsonPrimitive.content)
        assertEquals("unknown", result["foreground"]!!.jsonPrimitive.content)
    }

    @Test fun continuationRequiresCurrentScopeGrantTargetAndFreshSafeScreen() {
        fun gate(scope: Boolean = true, grant: Boolean = true, target: Boolean = true,
            status: String? = "observed", reason: String? = null) =
            handoffContinuation(scope, grant, target, status, reason)
        assertTrue(gate() is HandoffContinuation.Safe)
        assertTrue("revoked Grant must not continue", gate(grant = false) is HandoffContinuation.NotCurrent)
        assertTrue("out-of-scope Task must not continue", gate(scope = false) is HandoffContinuation.NotCurrent)
        assertTrue("replaced target must not continue", gate(target = false) is HandoffContinuation.NotCurrent)
        val sensitive = gate(status = "waiting_for_user", reason = "protected_input")
        assertTrue("still-sensitive screen stays in handoff", sensitive is HandoffContinuation.StillSensitive)
        assertEquals("protected_input", (sensitive as HandoffContinuation.StillSensitive).reason)
        assertTrue(gate(status = null) is HandoffContinuation.StillSensitive)
        assertTrue(gate(status = "unexpected_screen") is HandoffContinuation.StillSensitive)
    }
}
