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

/** SDK-verified request details and the separately attributed model explanation. */
class TargetAppReadConsent internal constructor(
    val host: String,
    val target: String,
    val packageName: String,
    val instruction: String,
    val explanation: String?,
)

internal class TargetAppReader(
    private val context: Context,
    private val authorizations: Authorizations,
    private val name: String,
    private val component: ComponentName,
    private val available: () -> Boolean,
    private val awaitRead: suspend () -> (() -> JsonObject)?,
    private val run: (suspend (TargetAppReadConsent, suspend (() -> JsonObject) -> JsonObject) -> JsonObject)? = null,
) {
    fun register(tools: HostTools, description: String) {
        tools.registerTargetAppReader(name, description, available, explanation = run != null) { arguments ->
            val reason = arguments["explanation"] as? JsonPrimitive
            when {
                arguments.isEmpty() -> observe(null)
                run != null && arguments.size == 1 && reason?.isString == true -> observe(reason.content)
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
            (run != null && (request.allowedApps?.contains(targetPackage) != true ||
                request.integrations?.contains(name) != true || request.targetApps[name] != targetPackage))
        ) return status("out_of_scope")
        if (!available()) return status("unavailable")
        val target = installedTarget() ?: return status("unavailable")
        val host = context.applicationInfo.loadLabel(context.packageManager).toString()
        val consent = TargetAppReadConsent(host, target.label, targetPackage, request.instruction, explanation)
        if (!authorizations.allowsTargetApp(target, task.id)) {
            val scope = withTimeoutOrNull(request.approvalTimeoutMillis) {
                call.targetPrompt<ApprovalScope>(HostUiKind.TargetAppGrant, { {} }) { activity, reply ->
                    grantTargetApp(activity, host, null, target, reply)
                }.value
            } ?: return status("rejected")
            if (target.identity != installedTarget()?.identity) return status("unavailable")
            authorizations.rememberTargetApp(target, scope, task.id, name)
        }

        suspend fun underGrant(read: () -> JsonObject): JsonObject =
            authorizations.withTargetGrant(target, task.id) {
                if (!available() || target.identity != installedTarget()?.identity) status("unavailable")
                else read()
            } ?: status("rejected")

        while (true) {
            if (!available() || target.identity != installedTarget()?.identity) return status("unavailable")
            if (!authorizations.allowsTargetApp(target, task.id)) return status("rejected")
            val confirm = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, { {} }) { activity, reply ->
                confirmTargetAppRead(activity, host, target, run != null, reply)
            }
            if (confirm.value == null) return status("cancelled")
            if (!available() || target.identity != installedTarget()?.identity) return status("unavailable")
            val observation = if (run == null) {
                val read = withTimeoutOrNull(30_000) { awaitRead() } ?: return status("unavailable")
                underGrant(read)
            } else {
                call.waitForUser(HostUiKind.UiOperationConsent) {
                    withTimeoutOrNull(request.approvalTimeoutMillis) { run.invoke(consent, ::underGrant) }
                } ?: return status("rejected")
            }

            if ((observation["status"] as? JsonPrimitive)?.content != "waiting_for_user") return observation
            val code = (observation["reason"] as? JsonPrimitive)?.content
            val pause = UiOperationPause.entries.firstOrNull { it.code == code }
            val kind = if (pause == null) HostUiKind.SensitiveScreen else HostUiKind.UiOperationPaused
            val returnTo = confirm.screen.activity.componentName
            val notify = {
                notifyTargetForeground(context, task.id, "Inquiry screen reading is paused. Return to review it.", returnTo)
            }
            val resume = call.screenHandoffPrompt(kind, if (run == null) null else notify) { activity, reply ->
                if (pause == null) resumeSensitiveScreen(activity, host, target, SensitiveScreenReason.from(code), reply)
                else resumePausedRead(activity, host, target, pause, reply)
            }
            if (resume.value == null) return status("cancelled")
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
