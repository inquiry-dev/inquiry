@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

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
    private val awaitRead: suspend () -> (suspend () -> CheckedTargetAppScreen)?,
) {
    @JvmSynthetic
    fun register(tools: HostTools, description: String) {
        tools.registerTargetAppReader(name, description, available, component.packageName.takeIf { screenshot }) { arguments ->
            if (arguments.isEmpty()) observe() else status("invalid_arguments")
        }
    }

    private suspend fun observe(): JsonObject {
        val call = checkNotNull(coroutineContext[HostUiCall])
        val task = call.task
        val request = task.initial.request
        val targetPackage = component.packageName
        if (!request.permitsIntegration(name) || request.allowedApps?.contains(targetPackage) == false ||
            request.targetApps[name]?.let { it != targetPackage } == true ||
            (screenshot && (request.allowedApps?.contains(targetPackage) != true ||
                request.targetApps[name] != targetPackage))
        ) return status("out_of_scope")
        if (!available()) return status("unavailable")
        val target = installedTarget() ?: return status("unavailable")
        val host = context.applicationInfo.loadLabel(context.packageManager).toString()
        if (!authorizations.allowsTargetApp(target, task.id)) {
            val scope = withTimeoutOrNull(request.approvalTimeoutMillis) {
                call.targetPrompt<ApprovalScope>(HostUiKind.TargetAppGrant, { {} }) { activity, reply ->
                    grantTargetApp(activity, host, null, target, reply)
                }.value
            } ?: return status("rejected")
            if (target.identity != installedTarget()?.identity) return status("unavailable")
            authorizations.rememberTargetApp(target, scope, task.id, name)
        }

        while (true) {
            if (!available() || target.identity != installedTarget()?.identity) return status("unavailable")
            if (!authorizations.allowsTargetApp(target, task.id)) return status("rejected")
            val confirm = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, { {} }) { activity, reply ->
                confirmTargetAppRead(activity, host, target, screenshot, reply)
            }
            if (confirm.value == null) return status("cancelled")
            if (!available() || target.identity != installedTarget()?.identity) return status("unavailable")
            val read = withTimeoutOrNull(30_000) { awaitRead() } ?: return status("unavailable")
            val screen = authorizations.withTargetGrant(target, task.id) {
                if (!available() || target.identity != installedTarget()?.identity) {
                    CheckedTargetAppScreen(status("unavailable"))
                } else read()
            } ?: return status("rejected")

            val observation = screen.observation
            val screenStatus = (observation["status"] as? JsonPrimitive)?.content
            if (screenStatus != "waiting_for_user") {
                if (screenshot && screenStatus == "screenshot_observed") {
                    coroutineContext[ScreenAttachment]?.image = screen.image
                }
                return observation
            }
            val reason = SensitiveScreenReason.from((observation["reason"] as? JsonPrimitive)?.content)
            val resume = call.sensitiveScreenPrompt { activity, reply ->
                resumeSensitiveScreen(activity, host, target, reason, reply)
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
