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
        // Continue alone never authorizes releasing a tree (the Grant panel promises a
        // separate approval per read): a launched-only result reports "launched" with
        // no tree and unknown foreground. It never claims "observed" or "acted"; the
        // Host resumes with one fresh read that carries its own one-read approval.
        assertEquals("launched", result["status"]!!.jsonPrimitive.content)
        assertEquals("unknown", result["foreground"]!!.jsonPrimitive.content)
        assertEquals("completed", result["handoff"]!!.jsonPrimitive.content)
        assertEquals("true", result["launched"]!!.jsonPrimitive.content)
        assertEquals("false", result["executed"]!!.jsonPrimitive.content)
        // JsonPrimitive(null as String?) encodes as JSON null, not a guessed tree.
        assertEquals(JsonPrimitive(null as String?), result["tree"])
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

    @Test fun restartedHandoffSynthesizesOnlyCategoryTargetAndEffectFlags() {
        val pending = SensitiveHandoffPending("call-1", "verification_code", "dev.inquiry.logistics",
            executed = false, launched = true, accepted = true)
        val observation = synthesizedHandoffObservation(pending)
        assertEquals("verification_code", observation["reason"]!!.jsonPrimitive.content)
        assertEquals("true", observation["launched"]!!.jsonPrimitive.content)
        assertEquals("true", observation["accepted"]!!.jsonPrimitive.content)
        val result = afterHandoffEffectResult(observation, executed = false)
        assertEquals("launched", result["status"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(null as String?), result["tree"])
        assertEquals("unknown", result["foreground"]!!.jsonPrimitive.content)
    }

    @Test fun restartedHandoffWithoutEffectReportsCompletionWithoutTreeOrReplay() {
        val result = handoffCompletedResult("verification_code", "dev.inquiry.logistics")
        assertEquals("handoff_completed", result["status"]!!.jsonPrimitive.content)
        assertEquals("completed", result["handoff"]!!.jsonPrimitive.content)
        assertEquals("verification_code", result["reason"]!!.jsonPrimitive.content)
        assertEquals("dev.inquiry.logistics", result["target"]!!.jsonPrimitive.content)
        assertEquals("false", result["executed"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(null as String?), result["tree"])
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
