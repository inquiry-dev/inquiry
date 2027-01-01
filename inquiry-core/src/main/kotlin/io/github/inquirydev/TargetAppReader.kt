@file:OptIn(InternalScreenCaptureApi::class, InternalUiOperationApi::class)

package io.github.inquirydev

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Shared by tool discovery and the checks immediately before a screen read or action. */
internal class TargetScreenScope(
    private val packageName: String,
    val overlay: Boolean,
    val screenshot: Boolean = false,
) {
    // Generic readers report out_of_scope at dispatch for a mismatched app.
    fun canOffer(request: TaskRequest, name: String): Boolean =
        if (overlay || screenshot) permits(request, name) else request.permitsIntegration(name)

    fun permits(request: TaskRequest, name: String): Boolean {
        if (!request.permitsIntegration(name)) return false
        if (overlay && request.integrations?.contains(name) != true) return false
        val allowed = request.allowedApps?.contains(packageName)
        val selected = request.targetApps[name]
        return if (overlay || screenshot) {
            allowed == true && selected == packageName
        } else {
            allowed != false && (selected == null || selected == packageName)
        }
    }
}

internal class TargetAppReader(
    private val context: Context,
    private val authorizations: Authorizations,
    private val name: String,
    private val component: ComponentName,
    private val available: () -> Boolean,
    private val screenshot: Boolean,
    private val logistics: SdkLogisticsReader? = null,
    private val awaitRead: suspend () -> (suspend () -> CheckedTargetAppScreen)? = { null },
) {
    private val screenScope = TargetScreenScope(component.packageName, overlay = logistics != null, screenshot = screenshot)

    @JvmSynthetic
    fun register(tools: HostTools, description: String) {
        tools.registerTargetAppReader(
            name, description, available, screenScope,
        ) { arguments ->
            val reason = arguments["explanation"] as? JsonPrimitive
            when {
                arguments.isEmpty() -> observe(null)
                screenScope.overlay && arguments.size == 1 && reason?.isString == true -> observe(reason.content)
                else -> status("invalid_arguments")
            }
        }
    }

    private suspend fun observe(explanation: String?): JsonObject {
        val call = checkNotNull(coroutineContext[HostUiCall])
        val task = call.task
        val request = task.initial.request
        val targetPackage = component.packageName
        val resumed = call.sensitiveResume
        if (!screenScope.permits(request, name)) return status("out_of_scope")
        if (resumed == null && !available()) return status("unavailable")
        val target = context.installedTarget(component) ?: return status("unavailable")
        if (resumed != null && resumed.targetPackage != targetPackage) return status("out_of_scope")
        val host = context.applicationInfo.loadLabel(context.packageManager).toString()
        val consent = TargetAppReadConsent(host, target.label, targetPackage, request.instruction, explanation)
        fun targetIsCurrent() = available() && target.identity == context.installedTarget(component)?.identity
        val interaction = TargetAppReadInteraction(call, authorizations, target, name, ::targetIsCurrent)

        suspend fun <T : Any> underGrant(read: suspend () -> T, unavailable: T): T? =
            authorizations.withTargetGrant(target, task.id) {
                if (targetIsCurrent()) read() else unavailable
            }

        suspend fun awaitHandoff(code: String?, returnTo: ComponentName?): Boolean {
            call.userAnswer = null
            val pause = UiOperationPause.entries.firstOrNull { it.code == code }
            val reason = SensitiveScreenReason.from(code)
            val kind = if (pause == null) HostUiKind.SensitiveScreen else HostUiKind.UiOperationPaused
            val notify = {
                notifyTargetForeground(context, task.id, "Inquiry screen reading is paused. Return to review it.", returnTo)
            }
            return call.screenHandoffPrompt(
                kind, if (screenScope.overlay) notify else null,
                category = pause?.code ?: reason.code, targetPackage = targetPackage,
                resumeInHandoff = pause == null,
            ) { activity, reply ->
                // Only a restarted handoff with the SDK overlay checks the screen at Continue.
                val check = resumed != null && logistics != null
                if (pause == null) resumeSensitiveScreen(activity, host, target, reason, reply, check)
                else resumePausedRead(activity, host, target, pause, reply, check)
            }.value != null
        }

        if (resumed != null) {
            // The previous approval and read are gone. Only Continue can initiate a
            // current target/Grant check and the SDK overlay's content-free safety check.
            var reason: String? = resumed.category
            while (true) {
                if (!awaitHandoff(reason, null)) return status("cancelled")
                if (!targetIsCurrent()) return status("unavailable")
                if (!authorizations.allowsTargetApp(target, task.id)) return status("rejected")
                // Readers without the Logistics safety probe re-enter their explicit
                // read confirmation, which checks the fresh screen before releasing data.
                if (logistics == null) break
                val check = call.withinHandoffDeadline {
                    logistics.verifySafeAfterHandoff(consent, interaction) { verify ->
                        underGrant(verify, status("unavailable")) ?: status("rejected")
                    }
                }
                if (!targetIsCurrent()) return status("unavailable")
                if (!authorizations.allowsTargetApp(target, task.id)) return status("rejected")
                val result = (check["status"] as? JsonPrimitive)?.content
                if (result == "rejected") return status("rejected")
                if (result == "observed" && (check["safe"] as? JsonPrimitive)?.content == "true") {
                    call.awaitReturn { notifyHandoffChecked(context, task.id) }
                    if (!targetIsCurrent()) return status("unavailable")
                    if (!authorizations.allowsTargetApp(target, task.id)) return status("rejected")
                    return handoffCompletedResult(resumed.category, targetPackage)
                }
                reason = (check["reason"] as? JsonPrimitive)?.content ?: reason
            }
        }

        if (!screenScope.overlay && !authorizations.allowsTargetApp(target, task.id)) {
            val scope = withTimeoutOrNull(request.approvalTimeoutMillis) {
                call.targetPrompt<ApprovalScope>(HostUiKind.TargetAppGrant, { {} }) { activity, reply ->
                    grantTargetApp(activity, host, null, target, reply)
                }.value
            } ?: return status("rejected").also { call.refused = true }
            if (target.identity != context.installedTarget(component)?.identity) return status("unavailable")
            authorizations.rememberTargetApp(target, scope, task.id, name)
        }

        while (true) {
            if (!targetIsCurrent()) return status("unavailable")
            if (!screenScope.overlay && !authorizations.allowsTargetApp(target, task.id)) return status("rejected")
            val confirm = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, { {} }) { activity, reply ->
                confirmTargetAppRead(activity, host, target, screenshot, screenScope.overlay, reply)
            }
            if (confirm.value == null) return status("cancelled").also { call.refused = true }
            if (!targetIsCurrent()) return status("unavailable")
            val observation = if (logistics != null) {
                logistics.read(consent, interaction) { read ->
                    underGrant(read, status("unavailable")) ?: status("rejected")
                }
            } else {
                var expired = false
                val screen = try {
                    // The reader may keep listening until this scope ends, so that arrival, the
                    // Grant check and the read share one watch for app switches.
                    coroutineScope {
                        val reading = this
                        // 30 seconds for arrival and settling only.
                        val deadline = launch {
                            delay(30_000)
                            expired = true
                            reading.cancel()
                        }
                        val read = awaitRead()
                        deadline.cancel()
                        if (read == null) return@coroutineScope status("unavailable").let(::CheckedTargetAppScreen)
                        underGrant(read, CheckedTargetAppScreen(status("unavailable")))
                    }
                } catch (cancelled: CancellationException) {
                    if (!expired) throw cancelled
                    currentCoroutineContext().ensureActive()
                    return status("unavailable")
                } ?: return status("rejected")
                if (screenshot && (screen.observation["status"] as? JsonPrimitive)?.content == "screenshot_observed") {
                    coroutineContext[ScreenAttachment]?.image = screen.image
                }
                screen.observation
            }

            if ((observation["status"] as? JsonPrimitive)?.content != "waiting_for_user") {
                // A revoked Grant is also reported rejected, without any prompt being declined.
                if (interaction.declined && (observation["status"] as? JsonPrimitive)?.content == "rejected") {
                    call.refused = true
                }
                return observation
            }
            val code = (observation["reason"] as? JsonPrimitive)?.content
            if (!awaitHandoff(code, confirm.screen.activity.componentName)) return status("cancelled")
            if (UiOperationPause.entries.any { it.code == code }) call.task.clearSensitiveHandoff()
        }
    }

    private fun status(value: String) = buildJsonObject { put("status", value) }
}

internal fun Context.installedTarget(component: ComponentName): UrlCandidate? {
    val manager = packageManager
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

internal fun notifyHandoffChecked(context: Context, taskId: String, returnTo: ComponentName? = null) =
    notifyTargetForeground(context, taskId, "Inquiry finished checking the screen. Return to continue.", returnTo)

internal enum class UiOperationPause(val code: String, val explanation: String) {
    Stopped("ui_operation_paused", "You paused screen reading."),
    UnexpectedWindow("unexpected_window", "The expected Logistics window changed or is covered."),
    OverlayUnavailable("overlay_unavailable", "Inquiry could not safely show the approval over Logistics.");
}

internal enum class SensitiveScreenReason(val code: String, val explanation: String) {
    Authentication("authentication", "The screen requires authentication."),
    Verification("verification_code", "The screen may contain a verification code."),
    Payment("payment_credentials", "The screen may contain payment credentials."),
    SystemAuthentication("system_authentication", "Android requires you to authenticate."),
    ProtectedWindow("protected_window", "Android or the app has protected this screen."),
    ProtectedInput("protected_input", "The screen contains a protected input.");

    companion object {
        fun from(code: String?) = entries.firstOrNull { it.code == code } ?: ProtectedInput
    }
}
