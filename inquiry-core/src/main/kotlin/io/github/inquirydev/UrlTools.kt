package io.github.inquirydev

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.util.Base64
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val OPEN_URL = "open_url"

internal val unconfirmedUrlHandoff = ToolResult(buildJsonObject {
    put("status", "unconfirmed")
    put("candidates", JsonNull)
})

@Serializable
internal enum class UrlStatus {
    @SerialName("available") Available,
    @SerialName("unconfirmed") Unconfirmed,
    @SerialName("cancelled") Cancelled,
    @SerialName("rejected") Rejected,
    @SerialName("unavailable") Unavailable,
    @SerialName("failed") Failed,
}

internal class UrlCandidate(
    val component: ComponentName,
    val label: String,
    val installationKey: String,
    private val lastUpdateTime: Long,
) {
    val packageName: String get() = component.packageName
    val identity get() = UrlTarget(packageName, component.className, installationKey, lastUpdateTime)
}

@Serializable
internal data class UrlTarget(
    val packageName: String,
    val activityName: String,
    val installationKey: String,
    val lastUpdateTime: Long,
)

internal class UrlTools(
    private val context: Context,
    private val fixedUrls: Set<String>,
    private val authorizations: Authorizations,
) {
    @Serializable
    private data class Open(val url: String, val suggestedApp: String? = null)

    @Serializable
    private data class Find(val action: String, val url: String)

    @Serializable
    private data class App(val packageName: String, val label: String)

    @Serializable
    private data class Result(val status: UrlStatus, val candidates: List<App>? = null)

    fun install(tools: HostTools) {
        tools.register<Find, Result>(
            "find_apps_for_action",
            "Find eligible Target Apps for action open_url and this exact URL. App labels come from those apps.",
        ) { find(it) }
        tools.register<Open, Result>(
            OPEN_URL,
            "Open an exact User-provided URL or a fixed page. suggestedApp can only preselect an eligible app. " +
                "An unconfirmed result means the app was opened without a result from it.",
        ) { Result(open(it)) }
    }

    private suspend fun find(input: Find): Result {
        if (input.action != OPEN_URL) return Result(UrlStatus.Unavailable)
        val task = checkNotNull(coroutineContext[HostUiCall]).task
        val request = task.initial.request
        if (outsideScope(request)) return Result(UrlStatus.Rejected)
        val url = verifiedUrl(request, input.url) ?: return Result(UrlStatus.Rejected)
        val candidates = candidates(request, url, task.checkpoint.urlTarget)
            .distinctBy { it.packageName }.map { App(it.packageName, it.label) }
        return if (candidates.isEmpty()) Result(UrlStatus.Unavailable)
        else Result(UrlStatus.Available, candidates)
    }

    private suspend fun open(input: Open): UrlStatus {
        val call = checkNotNull(coroutineContext[HostUiCall])
        val task = call.task
        val request = task.initial.request
        if (outsideScope(request)) return UrlStatus.Rejected
        val url = verifiedUrl(request, input.url) ?: return UrlStatus.Rejected
        task.declinedUrls[input.url]?.let { return it }
        fun declined(status: UrlStatus): UrlStatus {
            task.declinedUrls[input.url] = status
            return status
        }

        val notify = { notifyForeground(call) }
        val eligible = candidates(request, url, task.checkpoint.urlTarget).distinctBy { it.packageName }
        val target = when (eligible.size) {
            0 -> return UrlStatus.Unavailable
            1 -> eligible.single()
            else -> call.targetPrompt<UrlCandidate>(HostUiKind.AppSelection, notify) { activity, reply ->
                chooseUrlApp(activity, hostLabel(), input.url, eligible, input.suggestedApp, reply)
            }.value ?: return declined(UrlStatus.Cancelled)
        }
        val identity = target.identity
        task.lockUrlTarget(identity)
        if (candidates(request, url, identity).isEmpty()) return UrlStatus.Unavailable
        if (!authorizations.allowsTargetApp(target, task.id)) {
            val choice = withTimeoutOrNull(request.approvalTimeoutMillis) {
                call.targetPrompt<ApprovalScope>(HostUiKind.TargetAppGrant, notify) { activity, reply ->
                    grantUrlApp(activity, hostLabel(), input.url, target, reply)
                }
            }?.value ?: return declined(UrlStatus.Rejected)
            if (candidates(request, url, identity).isEmpty()) return UrlStatus.Unavailable
            authorizations.rememberTargetApp(target, choice, task.id)
        }

        while (true) {
            val takeover = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, notify) { activity, reply ->
                confirmUrlTakeover(activity, hostLabel(), input.url, target, reply)
            }
            if (takeover.value == null) return declined(UrlStatus.Cancelled)
            val status = authorizations.withTargetGrant(target, task.id) {
                when {
                    call.ui.current() !== takeover.screen -> null
                    candidates(request, url, identity).isEmpty() -> UrlStatus.Unavailable
                    else -> {
                        coroutineContext.ensureActive()
                        launch(takeover.screen.activity, url, target).also {
                            if (it == UrlStatus.Unconfirmed) {
                                // Once Android accepts the dispatch, a cancellation cannot erase it.
                                withContext(NonCancellable) { task.urlLaunched() }
                            }
                        }
                    }
                }.let(::Dispatch)
            } ?: return declined(UrlStatus.Rejected)
            // A confirmation on a departed screen cannot authorize a later takeover.
            status.result?.let { return it }
        }
    }

    private class Dispatch(val result: UrlStatus?)

    private fun verifiedUrl(request: TaskRequest, value: String): Uri? {
        if (value !in fixedUrls && value !in request.directUrls) return null
        val uri = try {
            URI(value)
        } catch (_: URISyntaxException) {
            return null
        }
        if (uri.scheme !in setOf("https", "http") || uri.host == null || uri.rawUserInfo != null ||
            uri.port > 65535 || value.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
        ) return null
        return Uri.parse(value)
    }

    private fun outsideScope(request: TaskRequest): Boolean {
        val allowed = request.allowedApps ?: return false
        val selected = request.targetApps[OPEN_URL]
        return allowed.isEmpty() || (selected != null && selected !in allowed)
    }

    private fun intent(url: Uri) = Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE)

    @Suppress("DEPRECATION")
    private fun candidates(request: TaskRequest, url: Uri, locked: UrlTarget?): List<UrlCandidate> {
        val selected = locked?.packageName ?: request.targetApps[OPEN_URL]
        val manager = context.packageManager
        val lockedInfo = if (locked == null) null else packageInfo(manager, locked.packageName) ?: return emptyList()
        val scoped = intent(url).setPackage(selected)
        return manager.queryIntentActivities(scoped, PackageManager.MATCH_DEFAULT_ONLY).mapNotNull { result ->
            val activity = result.activityInfo ?: return@mapNotNull null
            val app = activity.applicationInfo ?: return@mapNotNull null
            if (activity.packageName == context.packageName ||
                (selected != null && selected != activity.packageName) ||
                request.allowedApps?.contains(activity.packageName) == false ||
                !activity.exported || !activity.enabled || !app.enabled ||
                app.flags and ApplicationInfo.FLAG_SUSPENDED != 0 ||
                (activity.permission != null &&
                    context.checkSelfPermission(activity.permission) != PackageManager.PERMISSION_GRANTED)
            ) return@mapNotNull null

            val info = lockedInfo ?: packageInfo(manager, activity.packageName) ?: return@mapNotNull null
            targetCandidate(manager, activity, info)?.takeIf { locked == null || locked == it.identity }
        }
    }

    private fun launch(activity: Context, url: Uri, target: UrlCandidate): UrlStatus = try {
        activity.startActivity(intent(url).setComponent(target.component))
        UrlStatus.Unconfirmed
    } catch (_: ActivityNotFoundException) {
        UrlStatus.Unavailable
    } catch (_: SecurityException) {
        UrlStatus.Failed
    }

    private fun hostLabel() = context.applicationInfo.loadLabel(context.packageManager).toString()

    private fun notifyForeground(call: HostUiCall): () -> Unit {
        val returnIntent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return {}
        val manager = context.getSystemService(NotificationManager::class.java) ?: return {}
        if (!manager.areNotificationsEnabled()) return {}
        val channel = "inquiry-target-app"
        val tag = "inquiry-target-app/${call.task.id}"
        manager.createNotificationChannel(NotificationChannel(channel, "Return to Inquiry", NotificationManager.IMPORTANCE_DEFAULT))
        val pending = PendingIntent.getActivity(context, 0, returnIntent, PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Return to ${hostLabel()}")
            .setContentText("Review your pending request to open a link.")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(tag, 1, notification)
        } catch (_: SecurityException) {
            // The Host App may lose notification permission while the Task is running.
        }
        return { manager.cancel(tag, 1) }
    }

}

@Suppress("DEPRECATION")
internal fun packageInfo(manager: PackageManager, packageName: String) = try {
    // Android returns the original signing identity after a verified key rotation.
    manager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
} catch (_: PackageManager.NameNotFoundException) {
    null
}

@Suppress("DEPRECATION")
internal fun targetCandidate(manager: PackageManager, activity: ActivityInfo, info: PackageInfo): UrlCandidate? {
    val app = activity.applicationInfo ?: return null
    val signatures = info.signatures?.takeIf { it.isNotEmpty() } ?: return null
    val digest = MessageDigest.getInstance("SHA-256")
    val signer = signatures.map { Base64.getEncoder().encodeToString(digest.digest(it.toByteArray())) }
        .sorted().joinToString(",")
    return UrlCandidate(
        ComponentName(activity.packageName, activity.name),
        app.loadLabel(manager).toString().replace(untrustedLabelCharacters, " ").trim().take(100),
        "${app.uid}:${info.firstInstallTime}:$signer",
        info.lastUpdateTime,
    )
}

private val untrustedLabelCharacters = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
