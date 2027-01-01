@file:OptIn(InternalScreenCaptureApi::class, InternalUiOperationApi::class)

package io.github.inquirydev

import android.content.ComponentName
import android.content.Context
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Fixed synthetic Logistics actor. Every action is previewed and approved in the SDK overlay. */
internal class LogisticsTargetActor(
    private val context: Context,
    private val authorizations: Authorizations,
    private val name: String,
    private val component: ComponentName,
    private val available: () -> Boolean,
    private val actor: SdkLogisticsActor,
    private val extraConsequentialKeywords: Set<String>,
) {
    private val scope = TargetScreenScope(component.packageName, overlay = true)

    @JvmSynthetic
    fun register(tools: HostTools, description: String) {
        tools.registerScreenOperation(name, description, SCHEMA, available, scope) { arguments -> operate(arguments) }
    }

    private suspend fun operate(arguments: JsonObject): JsonObject {
        val call = checkNotNull(coroutineContext[HostUiCall])
        // A call resumed after a process restart has redacted arguments and must never
        // be parsed or replayed: it re-enters only the handoff wait below.
        val resumed = call.sensitiveResume
        val request = if (resumed == null) parse(arguments) ?: return status("invalid_arguments") else null
        val explanation = (arguments["explanation"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val task = call.task
        val taskRequest = task.initial.request
        val targetPackage = component.packageName
        fun scopeIsCurrent() = scope.permits(taskRequest, name)
        if (!scopeIsCurrent() || (resumed != null && resumed.targetPackage != targetPackage)) return status("out_of_scope")
        // A parked call only restores the waiting prompt. Continue checks capability again below.
        if (resumed == null && !available()) return status("unavailable")
        val target = context.installedTarget(component) ?: return status("unavailable")
        val host = context.applicationInfo.loadLabel(context.packageManager).toString()
        val consent = TargetAppReadConsent(host, target.label, targetPackage, taskRequest.instruction, explanation)
        fun targetIsCurrent() = available() && target.identity == context.installedTarget(component)?.identity
        val interaction = TargetAppReadInteraction(call, authorizations, target, name, ::targetIsCurrent)
        // A Grant this call started with or was given must still stand at Continue. A saved
        // record that does not say is treated the same way.
        val grantAtStart = if (resumed != null) resumed.grantHeld != false
            else authorizations.allowsTargetApp(target, task.id)
        fun grantHeld() = grantAtStart || interaction.grantHeld

        suspend fun <T : Any> underGrant(read: suspend () -> T, unavailable: T): T? =
            authorizations.withTargetGrant(target, task.id) {
                if (targetIsCurrent()) read() else unavailable
            }

        suspend fun awaitHandoff(
            code: String?,
            returnTo: ComponentName?,
            executed: Boolean = false,
            launched: Boolean = false,
            accepted: Boolean? = null,
        ): Boolean {
            call.userAnswer = null
            val pause = UiOperationPause.entries.firstOrNull { it.code == code }
            val kind = if (pause == null) HostUiKind.SensitiveScreen else HostUiKind.UiOperationPaused
            val notify = {
                notifyTargetForeground(context, task.id, "Inquiry screen operation is paused. Return to review it.", returnTo)
            }
            val resume = call.screenHandoffPrompt(
                kind, notify,
                category = if (pause == null) SensitiveScreenReason.from(code).code else pause.code,
                targetPackage = targetPackage,
                executed = executed, launched = launched, accepted = accepted, grantHeld = grantHeld(),
            ) { activity, reply ->
                if (pause == null) resumeSensitiveScreen(activity, host, target, SensitiveScreenReason.from(code), reply, grantHeld())
                else resumePausedRead(activity, host, target, pause, reply, grantHeld())
            }
            return resume.value != null
        }

        // After an explicit Continue, model continuation requires all of: current Task
        // scope, a still-valid Grant for this Task, the same signed target identity, and
        // one fresh safe-screen check, made once the User has brought the Target App back
        // to the front. That check is content-free and internal only:
        // Continue itself never authorizes releasing a tree (the Grant panel promises
        // a separate approval per read), so any newly read tree must come from a fresh
        // one-read approval through the normal read path. Still-sensitive stays in
        // handoff (one check per Continue, no polling, no sensitive content returned);
        // scope/Grant/target loss is terminal and never continues the model.
        // A call that never held a Grant has none to lose and may not read the screen: it
        // continues without the check, and the next read asks for Grant and approval.
        suspend fun verifyContinuation(returnTo: ComponentName?): HandoffContinuation = when {
            !scopeIsCurrent() || !targetIsCurrent() -> HandoffContinuation.NotCurrent
            !grantHeld() -> HandoffContinuation.Safe
            !authorizations.allowsTargetApp(target, task.id) -> HandoffContinuation.NotCurrent
            else -> {
                val check = call.withinHandoffDeadline {
                    actor.verifySafeAfterHandoff(consent, interaction) { verify ->
                        underGrant(verify, status("unavailable")) ?: status("rejected")
                    }
                }
                // Grant was current above and re-checked inside underGrant; Grant, scope and
                // target are re-evaluated after the wait so nothing stale can continue the model.
                suspend fun current(status: String?, reason: String?) = handoffContinuation(
                    scopeCurrent = scopeIsCurrent(),
                    grantCurrent = authorizations.allowsTargetApp(target, task.id),
                    targetCurrent = targetIsCurrent(),
                    safeScreenStatus = status,
                    safeScreenReason = reason,
                )
                val status = (check["status"] as? JsonPrimitive)?.content
                val continuation = current(
                    status?.takeIf { (check["safe"] as? JsonPrimitive)?.content == "true" },
                    (check["reason"] as? JsonPrimitive)?.content,
                )
                when {
                    status == "rejected" -> HandoffContinuation.NotCurrent
                    continuation != HandoffContinuation.Safe -> continuation
                    else -> {
                        // The User is still in Logistics: ask them back before going on.
                        call.awaitReturn { notifyHandoffChecked(context, task.id, returnTo) }
                        current("observed", null)
                    }
                }
            }
        }

        if (resumed != null) {
            // Process restarted during the handoff: wait for the User personally again.
            // Continue only re-checks scope, Grant, target and the sensitive state;
            // still-sensitive remains in handoff, and a pass continues from the fresh
            // screen without replaying the old action or releasing a tree.
            var currentCode: String? = resumed.category
            while (true) {
                if (!awaitHandoff(currentCode, null, resumed.executed, resumed.launched, resumed.accepted)) {
                    return status("cancelled")
                }
                when (val continuation = verifyContinuation(null)) {
                    HandoffContinuation.Safe -> return if (resumed.executed || resumed.launched) {
                        afterHandoffEffectResult(synthesizedHandoffObservation(resumed), resumed.executed)
                    } else {
                        handoffCompletedResult(resumed.category, targetPackage)
                    }
                    HandoffContinuation.NotCurrent -> return status("unavailable")
                    is HandoffContinuation.StillSensitive -> currentCode = continuation.reason ?: currentCode
                }
            }
        }
        val actionRequest = checkNotNull(request)

        while (true) {
            if (!targetIsCurrent()) return status("unavailable")
            val confirm = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, { {} }) { activity, reply ->
                confirmLogisticsAction(activity, host, target, actionRequest.kind, reply)
            }
            if (confirm.value == null) return status("cancelled").also { call.refused = true }
            if (!targetIsCurrent()) return status("unavailable")
            val observation = actor.act(
                consent,
                interaction,
                actionRequest,
                extraConsequentialKeywords,
            ) { act -> underGrant(act, status("unavailable")) ?: status("rejected") }

            val executed = (observation["executed"] as? JsonPrimitive)?.content == "true"
            // launched is authoritative when the SDK reports it; the OpenApp inference is only
            // a fallback for results that predate the field, never overriding an explicit false.
            val launched = if (observation.containsKey("launched")) {
                (observation["launched"] as? JsonPrimitive)?.content == "true"
            } else {
                actionRequest.kind == UiActionKind.OpenApp && executed
            }
            val effectHappened = executed || launched
            val waiting = (observation["status"] as? JsonPrimitive)?.content == "waiting_for_user"
            val code = (observation["reason"] as? JsonPrimitive)?.content
            // A revoked Grant is also reported rejected, without any prompt being declined.
            if (interaction.declined && (observation["status"] as? JsonPrimitive)?.content == "rejected") {
                call.refused = true
            }
            if (effectHappened) {
                if (!waiting) return observation
                // A sensitive readback after an action pauses all observation and model
                // continuation until the explicit safe handoff completes and the target is
                // freshly verified safe above. The action is then never replayed: the existed
                // effect is reported honestly with no inferred tree or foreground.
                var currentCode = code
                val accepted = (observation["accepted"] as? JsonPrimitive)?.booleanOrNull
                while (true) {
                    if (!awaitHandoff(currentCode, confirm.screen.activity.componentName, executed, launched, accepted)) {
                        return status("cancelled")
                    }
                    when (val continuation = verifyContinuation(confirm.screen.activity.componentName)) {
                        HandoffContinuation.Safe -> {
                            // The handoff is complete and the screen is verified safe, but
                            // no tree is released here: Continue is not a read approval.
                            // A launched-only effect reports "launched" (executed=false,
                            // tree=null, foreground unknown) without claiming observation;
                            // the Host resumes once via the normal read tool, which takes
                            // its own fresh one-read approval. The launch is never repeated
                            // and nothing is polled.
                            return afterHandoffEffectResult(observation, executed)
                        }
                        HandoffContinuation.NotCurrent -> return status("unavailable")
                        is HandoffContinuation.StillSensitive -> currentCode = continuation.reason ?: currentCode
                    }
                }
            }
            if (!waiting) return observation
            // Nothing executed or launched yet: after Continue, require the same fresh
            // verification before going on. The pause voided every screen number, so a numbered
            // action goes back to the model for a fresh read. Any other action re-enters the
            // takeover/approval flow, which re-approves it; nothing is silently replayed.
            var currentCode = code
            while (true) {
                if (!awaitHandoff(currentCode, confirm.screen.activity.componentName)) return status("cancelled")
                when (val continuation = verifyContinuation(confirm.screen.activity.componentName)) {
                    HandoffContinuation.Safe -> {
                        // Verified safe: the handoff is over, so later saves are normal
                        // again before the takeover/approval flow re-previews the action.
                        if (actionRequest.number != null || actionRequest.submitNumber != null) {
                            return handoffCompletedResult(checkNotNull(currentCode), targetPackage)
                        }
                        call.task.clearSensitiveHandoff()
                        break
                    }
                    HandoffContinuation.NotCurrent -> return status("unavailable")
                    is HandoffContinuation.StillSensitive -> currentCode = continuation.reason ?: currentCode
                }
            }
        }
    }

    private fun parse(arguments: JsonObject): LogisticsActionRequest? {
        val allowed = setOf("action", "number", "submit_number", "text", "wait_millis", "consequential", "explanation")
        if ((arguments.keys - allowed).isNotEmpty()) return null
        fun string(key: String) = (arguments[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun int(key: String) = (arguments[key] as? JsonPrimitive)?.intOrNull
        fun long(key: String) = (arguments[key] as? JsonPrimitive)?.longOrNull
        val kind = when (string("action")) {
            "click" -> UiActionKind.Click
            "long_click" -> UiActionKind.LongClick
            "type" -> UiActionKind.Type
            "scroll_forward" -> UiActionKind.ScrollForward
            "scroll_back" -> UiActionKind.ScrollBackward
            "back" -> UiActionKind.Back
            "open_app" -> UiActionKind.OpenApp
            "wait" -> UiActionKind.Wait
            else -> return null
        }
        val number = int("number")
        val submitNumber = int("submit_number")
        val text = string("text")
        val waitMillis = long("wait_millis")
        val consequential = (arguments["consequential"] as? JsonPrimitive)
            ?.takeUnless { it.isString }?.booleanOrNull ?: return null
        val needsNumber = kind in setOf(UiActionKind.Click, UiActionKind.LongClick, UiActionKind.Type,
            UiActionKind.ScrollForward, UiActionKind.ScrollBackward)
        if (needsNumber && (number == null || number < 1)) return null
        if (!needsNumber && number != null) return null
        if (kind != UiActionKind.Type && (text != null || submitNumber != null)) return null
        if (kind == UiActionKind.Type && (text == null || text.length > 500 || submitNumber?.let { it < 1 } == true)) return null
        if (kind != UiActionKind.Wait && waitMillis != null) return null
        if (kind == UiActionKind.Wait && waitMillis != null && waitMillis !in 0..10_000) return null
        return LogisticsActionRequest(kind, number, submitNumber, text, waitMillis, consequential)
    }

    private fun status(value: String) = buildJsonObject { put("status", value) }

    private companion object {
        const val SCHEMA = """{"type":"object","additionalProperties":false,"required":["action","consequential"],"properties":{"action":{"type":"string","enum":["click","long_click","type","scroll_forward","scroll_back","back","open_app","wait"]},"number":{"type":"integer","description":"Latest observed tree number for click, long_click, type and scroll."},"submit_number":{"type":"integer","description":"For type only: latest tree number of the submit control to activate after entering text, as one combined approved action."},"text":{"type":"string","description":"For type only: text to enter into the numbered field."},"wait_millis":{"type":"integer","minimum":0,"maximum":10000,"description":"For wait only."},"consequential":{"type":"boolean","description":"Declare true if this action may have a consequence outside the screen, otherwise false."},"explanation":{"type":"string","description":"Optional explanation shown to the user as model text."}}}"""
    }
}

/** Outcome of the fresh verification required before continuing after a handoff Continue. */
internal sealed interface HandoffContinuation {
    data object Safe : HandoffContinuation
    data object NotCurrent : HandoffContinuation
    data class StillSensitive(val reason: String?) : HandoffContinuation
}

/** Pure continuation gate: scope, Grant and target identity must all be current before any safe check counts. */
internal fun handoffContinuation(
    scopeCurrent: Boolean,
    grantCurrent: Boolean,
    targetCurrent: Boolean,
    safeScreenStatus: String?,
    safeScreenReason: String?,
): HandoffContinuation = when {
    !scopeCurrent || !grantCurrent || !targetCurrent -> HandoffContinuation.NotCurrent
    safeScreenStatus == "observed" -> HandoffContinuation.Safe
    else -> HandoffContinuation.StillSensitive(safeScreenReason)
}

/**
 * Result reported only after the safe handoff completed; no replay, tree, or guessed foreground.
 * A launched-only effect (launched=true, executed=false) reports "launched", never the
 * still-waiting "waiting_for_user" it arrived with and never "observed": no tree was read
 * for this result, and Continue alone is not a read approval. The Host resumes once via a
 * fresh read with its own one-read approval; the launch is never repeated.
 */
/** Rebuilds the minimal effect observation retained across a restart; no tree or parameters. */
internal fun synthesizedHandoffObservation(pending: SensitiveHandoffPending): JsonObject =
    buildJsonObject {
        put("status", "waiting_for_user")
        put("reason", pending.category)
        put("executed", pending.executed)
        put("launched", pending.launched)
        pending.accepted?.let { put("accepted", it) }
        put("foreground", "unknown")
    }

/**
 * Result after a restarted handoff whose pending action never took effect: the screen
 * is verified safe and the User completed the handoff personally, but no tree is
 * released and the old action is not replayed. The model continues from a fresh read
 * with its own one-read approval.
 */
internal fun handoffCompletedResult(category: String, targetPackage: String): JsonObject =
    buildJsonObject {
        put("status", "handoff_completed")
        put("handoff", "completed")
        put("reason", category)
        put("executed", false)
        put("launched", false)
        put("target", targetPackage)
        put("tree", JsonPrimitive(null as String?))
        put("foreground", "unknown")
    }

internal fun afterHandoffEffectResult(observation: JsonObject, executed: Boolean): JsonObject =
    buildJsonObject {
        observation.forEach { (key, value) -> put(key, value) }
        // accepted=false means the system did not accept the action: executed=true alone must
        // never be reported to the model as "acted". Missing accepted keeps the legacy acted
        // reading for executed results predating the field.
        val accepted = (observation["accepted"] as? JsonPrimitive)?.content
        val launched = (observation["launched"] as? JsonPrimitive)?.content == "true"
        if (executed && accepted != "false") put("status", "acted")
        else if (executed) put("status", "action_failed")
        else if (launched && accepted != "false") put("status", "launched")
        else if (launched) put("status", "action_failed")
        put("tree", JsonPrimitive(null as String?))
        put("foreground", JsonPrimitive("unknown"))
        put("handoff", JsonPrimitive("completed"))
    }
