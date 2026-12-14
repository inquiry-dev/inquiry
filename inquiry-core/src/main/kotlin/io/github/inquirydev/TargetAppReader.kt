@file:OptIn(InternalScreenCaptureApi::class, InternalUiOperationApi::class)

package io.github.inquirydev

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
    private val usesOverlay = logistics != null

    @JvmSynthetic
    fun register(tools: HostTools, description: String) {
        tools.registerTargetAppReader(
            name, description, available,
            imageTargetPackage = component.packageName.takeIf { screenshot },
            explanation = usesOverlay,
        ) { arguments ->
            val reason = arguments["explanation"] as? JsonPrimitive
            when {
                arguments.isEmpty() -> observe(null)
                usesOverlay && arguments.size == 1 && reason?.isString == true -> observe(reason.content)
                else -> status("invalid_arguments")
            }
        }
    }

    private suspend fun observe(explanation: String?): JsonObject {
        val call = checkNotNull(coroutineContext[HostUiCall])
        val task = call.task
        val request = task.initial.request
        val targetPackage = component.packageName
        if (!request.permitsIntegration(name) || request.allowedApps?.contains(targetPackage) == false ||
            request.targetApps[name]?.let { it != targetPackage } == true ||
            ((usesOverlay || screenshot) && (request.allowedApps?.contains(targetPackage) != true ||
                request.targetApps[name] != targetPackage)) ||
            (usesOverlay && request.integrations?.contains(name) != true)
        ) return status("out_of_scope")
        if (!available()) return status("unavailable")
        val target = installedTarget() ?: return status("unavailable")
        val host = context.applicationInfo.loadLabel(context.packageManager).toString()
        val consent = TargetAppReadConsent(host, target.label, targetPackage, request.instruction, explanation)
        fun targetIsCurrent() = available() && target.identity == installedTarget()?.identity
        if (!usesOverlay && !authorizations.allowsTargetApp(target, task.id)) {
            val scope = withTimeoutOrNull(request.approvalTimeoutMillis) {
                call.targetPrompt<ApprovalScope>(HostUiKind.TargetAppGrant, { {} }) { activity, reply ->
                    grantTargetApp(activity, host, null, target, reply)
                }.value
            } ?: return status("rejected")
            if (target.identity != installedTarget()?.identity) return status("unavailable")
            authorizations.rememberTargetApp(target, scope, task.id, name)
        }

        suspend fun <T : Any> underGrant(read: suspend () -> T, unavailable: T): T? =
            authorizations.withTargetGrant(target, task.id) {
                if (targetIsCurrent()) read() else unavailable
            }

        while (true) {
            if (!targetIsCurrent()) return status("unavailable")
            if (!usesOverlay && !authorizations.allowsTargetApp(target, task.id)) return status("rejected")
            val confirm = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, { {} }) { activity, reply ->
                confirmTargetAppRead(activity, host, target, screenshot, usesOverlay, reply)
            }
            if (confirm.value == null) return status("cancelled")
            if (!targetIsCurrent()) return status("unavailable")
            val observation = if (logistics != null) {
                logistics.read(
                    consent, TargetAppReadInteraction(call, authorizations, target, name, ::targetIsCurrent),
                ) { read -> underGrant(read, status("unavailable")) ?: status("rejected") }
            } else {
                val read = withTimeoutOrNull(30_000) { awaitRead() } ?: return status("unavailable")
                val screen = underGrant(read, CheckedTargetAppScreen(status("unavailable"))) ?: return status("rejected")
                if (screenshot && (screen.observation["status"] as? JsonPrimitive)?.content == "screenshot_observed") {
                    coroutineContext[ScreenAttachment]?.image = screen.image
                }
                screen.observation
            }

            if ((observation["status"] as? JsonPrimitive)?.content != "waiting_for_user") return observation
            call.userAnswer = null
            val code = (observation["reason"] as? JsonPrimitive)?.content
            val pause = UiOperationPause.entries.firstOrNull { it.code == code }
            val kind = if (pause == null) HostUiKind.SensitiveScreen else HostUiKind.UiOperationPaused
            val returnTo = confirm.screen.activity.componentName
            val notify = {
                notifyTargetForeground(context, task.id, "Inquiry screen reading is paused. Return to review it.", returnTo)
            }
            val resume = call.screenHandoffPrompt(
                kind, if (usesOverlay) notify else null,
                category = if (pause == null) SensitiveScreenReason.from(code).code else pause.code,
                targetPackage = targetPackage,
                resumeInHandoff = false,
            ) { activity, reply ->
                if (pause == null) resumeSensitiveScreen(activity, host, target, SensitiveScreenReason.from(code), reply)
                else resumePausedRead(activity, host, target, pause, reply)
            }
            if (resume.value == null) return status("cancelled")
            call.task.clearSensitiveHandoff()
        }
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
}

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
