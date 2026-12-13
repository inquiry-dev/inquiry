package io.github.inquirydev

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import java.security.MessageDigest
import java.util.Base64
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val unconfirmedHandoff = handoffResult("unconfirmed")
internal val rejectedDataTransfer = handoffResult("rejected", rejected = true)
internal class DataTransferRejected : Exception()

private fun handoffResult(status: String, rejected: Boolean = false) = ToolResult(
    buildJsonObject {
        put("status", status)
        put("candidates", JsonNull)
    },
    rejected = rejected,
)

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
    private data class Find(val action: String, val url: String? = null)

    @Serializable
    private data class App(val packageName: String, val label: String)

    @Serializable
    private data class Result(val status: UrlStatus, val candidates: List<App>? = null)

    fun install(tools: HostTools) {
        tools.register<Find, Result>(
            "find_apps_for_action",
            "Find eligible Target Apps for open_url, share_text, compose_email, compose_sms, dial or open_map. " +
                "For open_url, supply the exact URL. App names come from those apps.",
        ) { find(it) }
        tools.register<OpenUrl, Result>(
            OPEN_URL,
            "Open an HTTP or HTTPS URL. URLs other than fixed pages and exact User-provided links require " +
                "one-time approval. suggestedApp can only preselect an eligible app. " +
                "Ask the User to confirm any outcome that later work depends on.",
        ) { Result(openUrl(it)) }
        tools.registerHandoff<ShareText>(HandoffAction.ShareText, "Open an app with text to share.", ShareText::handoff)
        tools.registerHandoff<ComposeEmail>(HandoffAction.ComposeEmail,
            "Open an email draft for the User. The User sends it.", ComposeEmail::handoff)
        tools.registerHandoff<ComposeSms>(HandoffAction.ComposeSms,
            "Open an SMS draft for the User. The User sends it.", ComposeSms::handoff)
        tools.registerHandoff<Dial>(HandoffAction.Dial,
            "Open a dialer with the requested number. The User places the call.", Dial::handoff)
        tools.registerHandoff<OpenMap>(HandoffAction.OpenMap, "Open a map with the supplied query.", OpenMap::handoff)
    }

    private inline fun <reified A : Any> HostTools.registerHandoff(
        action: HandoffAction,
        description: String,
        crossinline prepare: (A) -> Handoff?,
    ) {
        register<A, Result>(action.toolName, "$description One-time approval is required. " +
            "Ask the User to confirm any outcome that later work depends on.") { input ->
            Result(prepare(input)?.let { open(it) } ?: UrlStatus.Rejected)
        }
    }

    private suspend fun find(input: Find): Result {
        val action = HandoffAction.entries.firstOrNull { it.toolName == input.action }
            ?: return Result(UrlStatus.Unavailable)
        val task = checkNotNull(coroutineContext[HostUiCall]).task
        val request = task.initial.request
        if (outsideScope(request, action)) return Result(UrlStatus.Rejected)
        val intent = if (action == HandoffAction.OpenUrl) {
            val url = input.url?.let(::webUrl) ?: return Result(UrlStatus.Rejected)
            action.intent(url)
        } else action.intent()
        val candidates = candidates(request, action, intent, task.checkpoint.targetFor(action))
            .distinctBy { it.packageName }.map { App(it.packageName, it.label) }
        return if (candidates.isEmpty()) Result(UrlStatus.Unavailable)
        else Result(UrlStatus.Available, candidates)
    }

    private suspend fun openUrl(input: OpenUrl): UrlStatus {
        val request = checkNotNull(coroutineContext[HostUiCall]).task.initial.request
        val fixed = input.url in fixedUrls || input.url in request.directUrls
        if (!fixed && input.url.length > MAX_TRANSFER_LENGTH) return UrlStatus.Rejected
        val uri = webUrl(input.url) ?: return UrlStatus.Rejected
        val action = HandoffAction.OpenUrl
        return open(Handoff(action, action.intent(uri), listOf("URL" to input.url), input, fixed))
    }

    private suspend fun open(handoff: Handoff): UrlStatus {
        val call = checkNotNull(coroutineContext[HostUiCall])
        val task = call.task
        val request = task.initial.request
        val action = handoff.action
        if (outsideScope(request, action)) return UrlStatus.Rejected
        if (!handoff.fixedUrl && handoff.fields.any { !Charsets.UTF_8.newEncoder().canEncode(it.second) }) {
            return UrlStatus.Rejected
        }
        val key = handoff.rejectionKey()
        if (key in task.checkpoint.rejectedTransfers) throw DataTransferRejected()
        task.declinedHandoffs[key]?.let { return it }
        fun declined(status: UrlStatus): UrlStatus {
            task.declinedHandoffs[key] = status
            return status
        }

        fun candidates(locked: UrlTarget?) = candidates(request, action, handoff.intent, locked)
        val notify = { notifyForeground(call, action) }
        val eligible = candidates(task.checkpoint.targetFor(action)).distinctBy { it.packageName }
        val target = when (eligible.size) {
            0 -> return UrlStatus.Unavailable
            1 -> eligible.single()
            else -> call.targetPrompt<UrlCandidate>(HostUiKind.AppSelection, notify) { activity, reply ->
                chooseUrlApp(activity, hostLabel(), handoff, eligible, reply)
            }.value ?: return declined(UrlStatus.Cancelled)
        }
        val identity = target.identity
        task.lockHandoffTarget(action, identity)
        if (candidates(identity).isEmpty()) return UrlStatus.Unavailable
        if (!authorizations.allowsTargetApp(target, task.id)) {
            val choice = withTimeoutOrNull(request.approvalTimeoutMillis) {
                call.targetPrompt<ApprovalScope>(HostUiKind.TargetAppGrant, notify) { activity, reply ->
                    grantUrlApp(activity, hostLabel(), handoff.description, target, reply)
                }
            }?.value ?: return declined(UrlStatus.Rejected)
            if (candidates(identity).isEmpty()) return UrlStatus.Unavailable
            authorizations.rememberTargetApp(target, choice, task.id, action.toolName)
        }

        while (true) {
            val takeover = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, notify) { activity, reply ->
                confirmUrlTakeover(activity, hostLabel(), handoff, target, reply)
            }
            if (takeover.value == null) return declined(UrlStatus.Cancelled)
            if (!handoff.fixedUrl) {
                if (candidates(identity).isEmpty()) return UrlStatus.Unavailable
                val approval = withTimeoutOrNull(request.approvalTimeoutMillis) {
                    val choice = call.targetPromptOn<Unit>(takeover.screen, HostUiKind.DataTransferApproval) { activity, reply ->
                        approveDataTransfer(activity, hostLabel(), request.instruction, target, handoff, reply)
                    }
                    when {
                        choice == null -> DataApproval.Departed
                        choice.value == null -> DataApproval.Rejected
                        else -> DataApproval.Allowed
                    }
                } ?: DataApproval.Rejected
                when (approval) {
                    DataApproval.Departed -> continue
                    DataApproval.Rejected -> {
                        task.rejectTransfer(key)
                        throw DataTransferRejected()
                    }
                    DataApproval.Allowed -> Unit
                }
            }
            val status = authorizations.withTargetGrant(target, task.id) {
                when {
                    call.ui.current() !== takeover.screen -> null
                    candidates(identity).isEmpty() -> UrlStatus.Unavailable
                    else -> {
                        coroutineContext.ensureActive()
                        launch(takeover.screen.activity, handoff.intent, target).also {
                            if (it == UrlStatus.Unconfirmed) {
                                // Once Android accepts the dispatch, a cancellation cannot erase it.
                                withContext(NonCancellable) { task.handoffLaunched(action) }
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

    private enum class DataApproval { Departed, Rejected, Allowed }

    private fun Handoff.rejectionKey(): String {
        val transfer = Json.encodeToString(listOf(action.toolName) + fields.map { it.second })
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(transfer.toByteArray()))
    }

    private fun outsideScope(request: TaskRequest, action: HandoffAction): Boolean {
        val allowed = request.allowedApps ?: return false
        val selected = request.targetApps[action.toolName]
        return allowed.isEmpty() || (selected != null && selected !in allowed)
    }

    @Suppress("DEPRECATION")
    private fun candidates(
        request: TaskRequest,
        action: HandoffAction,
        intent: Intent,
        locked: UrlTarget?,
    ): List<UrlCandidate> {
        val selected = locked?.packageName ?: request.targetApps[action.toolName]
        val manager = context.packageManager
        val lockedInfo = if (locked == null) null else packageInfo(manager, locked.packageName) ?: return emptyList()
        val scoped = intent.cloneFilter().setPackage(selected)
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
            val signatures = info.signatures?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val digest = MessageDigest.getInstance("SHA-256")
            val signer = signatures.map { Base64.getEncoder().encodeToString(digest.digest(it.toByteArray())) }
                .sorted().joinToString(",")
            val candidate = UrlCandidate(
                ComponentName(activity.packageName, activity.name),
                app.loadLabel(manager).toString().replace(untrustedLabelCharacters, " ").trim().take(100),
                "${app.uid}:${info.firstInstallTime}:$signer",
                info.lastUpdateTime,
            )
            candidate.takeIf { locked == null || locked == it.identity }
        }
    }

    @Suppress("DEPRECATION")
    private fun packageInfo(manager: PackageManager, packageName: String) = try {
        // Android returns the original signing identity after a verified key rotation.
        manager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun launch(activity: Context, intent: Intent, target: UrlCandidate): UrlStatus = try {
        activity.startActivity(Intent(intent).setComponent(target.component))
        UrlStatus.Unconfirmed
    } catch (_: ActivityNotFoundException) {
        UrlStatus.Unavailable
    } catch (_: SecurityException) {
        UrlStatus.Failed
    }

    private fun hostLabel() = context.applicationInfo.loadLabel(context.packageManager).toString()

    private fun notifyForeground(call: HostUiCall, action: HandoffAction): () -> Unit {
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
            .setContentText(if (action == HandoffAction.OpenUrl) "Review your pending request to open a link."
                else "Review your pending app handoff.")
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

    private companion object {
        val untrustedLabelCharacters = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
    }
}
