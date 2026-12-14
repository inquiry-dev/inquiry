@file:OptIn(InternalScreenCaptureApi::class, InternalUiOperationApi::class)

package io.github.inquirydev

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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
    @JvmSynthetic
    fun register(tools: HostTools, description: String) {
        tools.registerScreenOperation(name, description, SCHEMA) { arguments -> operate(arguments) }
    }

    private suspend fun operate(arguments: JsonObject): JsonObject {
        val request = parse(arguments) ?: return status("invalid_arguments")
        val explanation = (arguments["explanation"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val call = checkNotNull(coroutineContext[HostUiCall])
        val task = call.task
        val taskRequest = task.initial.request
        val targetPackage = component.packageName
        fun scopeIsCurrent() = taskRequest.permitsIntegration(name) && taskRequest.allowedApps?.contains(targetPackage) == true &&
            taskRequest.targetApps[name] == targetPackage && taskRequest.integrations?.contains(name) == true
        if (!scopeIsCurrent()) return status("out_of_scope")
        if (!available()) return status("unavailable")
        val target = installedTarget() ?: return status("unavailable")
        val host = context.applicationInfo.loadLabel(context.packageManager).toString()
        val consent = TargetAppReadConsent(host, target.label, targetPackage, taskRequest.instruction, explanation)
        fun targetIsCurrent() = available() && target.identity == installedTarget()?.identity
        val interaction = TargetAppReadInteraction(call, authorizations, target, name, ::targetIsCurrent)

        suspend fun <T : Any> underGrant(read: suspend () -> T, unavailable: T): T? =
            authorizations.withTargetGrant(target, task.id) {
                if (targetIsCurrent()) read() else unavailable
            }

        while (true) {
            if (!targetIsCurrent()) return status("unavailable")
            val confirm = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, { {} }) { activity, reply ->
                confirmLogisticsAction(activity, host, target, request.kind, reply)
            }
            if (confirm.value == null) return status("cancelled")
            if (!targetIsCurrent()) return status("unavailable")
            val observation = actor.act(
                consent,
                interaction,
                request,
                extraConsequentialKeywords,
            ) { act -> underGrant(act, status("unavailable")) ?: status("rejected") }

            suspend fun awaitHandoff(code: String?): Boolean {
                call.userAnswer = null
                val pause = UiOperationPause.entries.firstOrNull { it.code == code }
                val kind = if (pause == null) HostUiKind.SensitiveScreen else HostUiKind.UiOperationPaused
                val returnTo = confirm.screen.activity.componentName
                val notify = {
                    notifyTargetForeground(context, task.id, "Inquiry screen operation is paused. Return to review it.", returnTo)
                }
                val resume = call.screenHandoffPrompt(kind, notify) { activity, reply ->
                    if (pause == null) resumeSensitiveScreen(activity, host, target, SensitiveScreenReason.from(code), reply)
                    else resumePausedRead(activity, host, target, pause, reply)
                }
                return resume.value != null
            }

            // After an explicit Continue, model continuation requires all of: current Task
            // scope, a still-valid Grant for this Task, the same signed target identity, and
            // one fresh safe-screen check. Still-sensitive stays in handoff (one check per
            // Continue, no polling, no sensitive content returned); scope/Grant/target loss
            // is terminal and never continues the model with an acted result.
            suspend fun verifyContinuation(): HandoffContinuation = when {
                !scopeIsCurrent() || !targetIsCurrent() -> HandoffContinuation.NotCurrent
                !authorizations.allowsTargetApp(target, task.id) -> HandoffContinuation.NotCurrent
                else -> {
                    val check = actor.verifySafeAfterHandoff(consent, interaction) { verify ->
                        underGrant(verify, status("unavailable")) ?: status("rejected")
                    }
                    // Grant was current above and re-checked inside underGrant; scope/target are
                    // re-evaluated after the screen check so nothing stale can continue the model.
                    handoffContinuation(
                        scopeCurrent = scopeIsCurrent(),
                        grantCurrent = (check["status"] as? JsonPrimitive)?.content != "rejected",
                        targetCurrent = targetIsCurrent(),
                        safeScreenStatus = (check["status"] as? JsonPrimitive)?.content
                            ?.takeIf { (check["safe"] as? JsonPrimitive)?.content == "true" },
                        safeScreenReason = (check["reason"] as? JsonPrimitive)?.content,
                    )
                }
            }

            val executed = (observation["executed"] as? JsonPrimitive)?.content == "true"
            // launched is authoritative when the SDK reports it; the OpenApp inference is only
            // a fallback for results that predate the field, never overriding an explicit false.
            val launched = if (observation.containsKey("launched")) {
                (observation["launched"] as? JsonPrimitive)?.content == "true"
            } else {
                request.kind == UiActionKind.OpenApp && executed
            }
            val effectHappened = executed || launched
            val waiting = (observation["status"] as? JsonPrimitive)?.content == "waiting_for_user"
            val code = (observation["reason"] as? JsonPrimitive)?.content
            if (effectHappened) {
                if (!waiting) return observation
                // A sensitive readback after an action pauses all observation and model
                // continuation until the explicit safe handoff completes and the target is
                // freshly verified safe above. The action is then never replayed: the existed
                // effect is reported honestly with no inferred tree or foreground.
                var currentCode = code
                while (true) {
                    if (!awaitHandoff(currentCode)) return status("cancelled")
                    when (val continuation = verifyContinuation()) {
                        HandoffContinuation.Safe -> {
                            if (!executed && launched) {
                                // Launched-only effect: nothing executed, so a completed
                                // handoff must not report waiting_for_user (a terminal
                                // pause to consumers). Take one fresh safe read now --
                                // only after this explicit successful handoff, under the
                                // same Grant/scope/target checks -- and report its tree.
                                // A still-sensitive read re-enters handoff; the launch is
                                // never repeated.
                                val fresh = actor.readSafeAfterHandoff(consent, interaction) { read ->
                                    underGrant(read, status("unavailable")) ?: status("rejected")
                                }
                                val freshStatus = (fresh["status"] as? JsonPrimitive)?.content
                                when {
                                    !scopeIsCurrent() || !targetIsCurrent() ||
                                        (fresh["status"] as? JsonPrimitive)?.content == "rejected" ->
                                        return status("unavailable")
                                    freshStatus == "observed" ->
                                        return afterHandoffLaunchedResult(observation, fresh)
                                    freshStatus == "waiting_for_user" ->
                                        currentCode = (fresh["reason"] as? JsonPrimitive)?.content ?: currentCode
                                    else -> return afterHandoffEffectResult(observation, executed)
                                }
                            } else {
                                return afterHandoffEffectResult(observation, executed)
                            }
                        }
                        HandoffContinuation.NotCurrent -> return status("unavailable")
                        is HandoffContinuation.StillSensitive -> currentCode = continuation.reason ?: currentCode
                    }
                }
            }
            if (!waiting) return observation
            // Nothing executed or launched yet: after Continue, require the same fresh
            // verification before re-entering the takeover/approval flow (which re-previews
            // and re-approves; the old action is never silently replayed).
            var currentCode = code
            while (true) {
                if (!awaitHandoff(currentCode)) return status("cancelled")
                when (val continuation = verifyContinuation()) {
                    HandoffContinuation.Safe -> break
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
        val consequential = (arguments["consequential"] as? JsonPrimitive)?.booleanOrNull ?: false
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

    private fun installedTarget(): UrlCandidate? {
        val manager = context.packageManager
        val activity = try {
            manager.getActivityInfo(component, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }
        val app = activity.applicationInfo ?: return null
        if (!activity.enabled || !app.enabled || app.flags and ApplicationInfo.FLAG_SUSPENDED != 0) return null
        val info = packageInfo(manager, activity.packageName) ?: return null
        return targetCandidate(manager, activity, info)
    }

    private fun status(value: String) = buildJsonObject { put("status", value) }

    private companion object {
        const val SCHEMA = """{"type":"object","additionalProperties":false,"properties":{"action":{"type":"string","enum":["click","long_click","type","scroll_forward","scroll_back","back","open_app","wait"]},"number":{"type":"integer","description":"Latest observed tree number for click, long_click, type and scroll."},"submit_number":{"type":"integer","description":"For type only: latest tree number of the submit control to activate after entering text, as one combined approved action."},"text":{"type":"string","description":"For type only: text to enter into the numbered field."},"wait_millis":{"type":"integer","minimum":0,"maximum":10000,"description":"For wait only."},"consequential":{"type":"boolean","description":"Set when this action may have a consequence outside the screen."},"explanation":{"type":"string","description":"Optional explanation shown to the user as model text."}}}"""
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
 * A launched-only effect (launched=true, executed=false) reports "observed", never the
 * still-waiting "waiting_for_user" it arrived with: the User already continued, so claiming
 * a refusal to continue would stop consumers at a screen that is verified safe. Its tree
 * stays null and foreground unknown here -- the caller supplies the fresh safe read (see
 * [afterHandoffLaunchedResult]); consumers treat observed with no tree as "read again".
 */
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
        else if (launched && accepted != "false") put("status", "observed")
        else if (launched) put("status", "action_failed")
        put("tree", JsonPrimitive(null as String?))
        put("foreground", JsonPrimitive("unknown"))
        put("handoff", JsonPrimitive("completed"))
    }

/**
 * Launched-only handoff result merged with the one fresh safe read taken after the
 * explicit Continue: the read's status/tree/foreground are reported honestly, with the
 * launch preserved (executed stays false -- nothing was acted) and no duplicate launch.
 */
internal fun afterHandoffLaunchedResult(observation: JsonObject, fresh: JsonObject): JsonObject =
    buildJsonObject {
        fresh.forEach { (key, value) -> put(key, value) }
        observation["action"]?.let { put("action", it) }
        put("executed", JsonPrimitive(false))
        put("launched", JsonPrimitive(true))
        put("handoff", JsonPrimitive("completed"))
    }
