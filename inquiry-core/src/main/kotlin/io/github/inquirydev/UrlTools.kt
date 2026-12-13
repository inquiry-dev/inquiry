package io.github.inquirydev

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.net.URI
import java.net.URISyntaxException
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
    @SerialName("completed") Completed,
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
    private data class Find(val action: String, val url: String? = null, val mimeType: String? = null)

    @Serializable
    private data class App(val packageName: String, val label: String)

    @Serializable
    private data class Result(val status: UrlStatus, val candidates: List<App>? = null)

    fun install(tools: HostTools, documents: DocumentTools?) {
        tools.register<Find, Result>(
            "find_apps_for_action",
            "Find eligible Target Apps for open_url (url) or a document picker action (mimeType). " +
                "App labels come from those apps.",
        ) { find(it, documents) }
        tools.register<Open, Result>(
            OPEN_URL,
            "Open an exact User-provided URL or a fixed page. suggestedApp can only preselect an eligible app. " +
                "An unconfirmed result means the app was opened without a result from it.",
        ) { Result(open(it)) }
    }

    private suspend fun find(input: Find, documents: DocumentTools?): Result {
        if (input.action != OPEN_URL) {
            val found = documents?.find(input.action, input.mimeType) ?: return Result(UrlStatus.Unavailable)
            return Result(found.first, found.second?.map { App(it.packageName, it.label) })
        }
        val task = checkNotNull(coroutineContext[HostUiCall]).task
        val request = task.initial.request
        if (outsideScope(request)) return Result(UrlStatus.Rejected)
        val url = input.url?.let { verifiedUrl(request, it) } ?: return Result(UrlStatus.Rejected)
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
                chooseTargetApp(activity, hostLabel(), input.url, eligible, input.suggestedApp, reply)
            }.value ?: return declined(UrlStatus.Cancelled)
        }
        val identity = target.identity
        task.lockUrlTarget(identity)
        if (candidates(request, url, identity).isEmpty()) return UrlStatus.Unavailable
        if (!authorizations.allowsTargetApp(target, task.id)) {
            val choice = withTimeoutOrNull(request.approvalTimeoutMillis) {
                call.targetPrompt<ApprovalScope>(HostUiKind.TargetAppGrant, notify) { activity, reply ->
                    grantTargetApp(activity, hostLabel(), input.url, target, reply)
                }
            }?.value ?: return declined(UrlStatus.Rejected)
            if (candidates(request, url, identity).isEmpty()) return UrlStatus.Unavailable
            authorizations.rememberTargetApp(target, choice, task.id)
        }

        while (true) {
            val takeover = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, notify) { activity, reply ->
                confirmTargetTakeover(activity, hostLabel(), input.url, target, reply)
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

    private fun candidates(request: TaskRequest, url: Uri, locked: UrlTarget?) =
        targetCandidates(context, intent(url), request.allowedApps, request.targetApps[OPEN_URL], locked)

    private fun launch(activity: Context, url: Uri, target: UrlCandidate): UrlStatus = try {
        activity.startActivity(intent(url).setComponent(target.component))
        UrlStatus.Unconfirmed
    } catch (_: ActivityNotFoundException) {
        UrlStatus.Unavailable
    } catch (_: SecurityException) {
        UrlStatus.Failed
    }

    private fun hostLabel() = context.applicationInfo.loadLabel(context.packageManager).toString()

    private fun notifyForeground(call: HostUiCall): () -> Unit =
        notifyTargetForeground(context, call.task.id, "Review your pending request to open a link.")
}
