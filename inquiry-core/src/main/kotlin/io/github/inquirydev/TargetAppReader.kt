package io.github.inquirydev

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class TargetAppReader(
    private val context: Context,
    private val authorizations: Authorizations,
    private val name: String,
    private val component: ComponentName,
    private val available: () -> Boolean,
    private val awaitRead: suspend () -> (() -> JsonObject)?,
) {
    fun register(tools: HostTools, description: String) {
        tools.registerTargetAppReader(name, description, available) { arguments ->
            if (arguments.isEmpty()) observe() else status("invalid_arguments")
        }
    }

    private suspend fun observe(): JsonObject {
        val call = checkNotNull(coroutineContext[HostUiCall])
        val task = call.task
        val request = task.initial.request
        val targetPackage = component.packageName
        if (request.allowedApps?.contains(targetPackage) == false ||
            request.targetApps[name]?.let { it != targetPackage } == true
        ) return status("out_of_scope")
        if (!available()) return status("unavailable")
        val target = installedTarget() ?: return status("unavailable")
        val host = context.applicationInfo.loadLabel(context.packageManager).toString()
        if (!authorizations.allowsTargetApp(target, task.id)) {
            val scope = withTimeoutOrNull(request.approvalTimeoutMillis) {
                call.targetPrompt<ApprovalScope>(HostUiKind.TargetAppGrant, { {} }) { activity, reply ->
                    grantUrlApp(activity, host, null, target, reply)
                }.value
            } ?: return status("rejected")
            if (target.identity != installedTarget()?.identity) return status("unavailable")
            authorizations.rememberTargetApp(target, scope, task.id)
        }

        val confirm = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, { {} }) { activity, reply ->
            confirmTargetAppRead(activity, host, target, reply)
        }
        if (confirm.value == null) return status("cancelled")
        if (!available()) return status("unavailable")
        val read = withTimeoutOrNull(30_000) { awaitRead() } ?: return status("unavailable")
        return authorizations.withTargetGrant(target, task.id) {
            if (!available() || target.identity != installedTarget()?.identity) status("unavailable")
            else read()
        } ?: status("rejected")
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
