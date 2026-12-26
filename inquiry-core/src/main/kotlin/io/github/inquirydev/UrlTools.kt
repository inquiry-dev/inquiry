package io.github.inquirydev

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import java.security.MessageDigest
import java.util.Base64
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val unconfirmedHandoff = handoffResult("unconfirmed")
internal val rejectedDataTransfer = handoffResult("rejected", rejected = true)
internal class DataTransferRejected : Exception()
internal const val FIND_APPS = "find_apps_for_action"
private val handoffJson = Json { encodeDefaults = true }

internal class RegisteredAppIntegration(
    val name: String,
    val description: String,
    val candidatePackages: Set<String>,
    val prepare: (JsonObject) -> ActivityRequest,
) {
    fun handoff(arguments: JsonObject): Handoff? {
        val activity = prepare(arguments)
        val fields = activity.fields()
        if (fields.sumOf { (key, value) -> key.length.toLong() + value.length } > MAX_TRANSFER_LENGTH) return null
        return Handoff(name, description, activity.intent(), fields, integrationProposal,
            candidatePackages = candidatePackages)
    }
}

private val integrationProposal = object : HandoffProposal {
    override val suggestedApp: String? = null
    override val modelExplanation: String? = null
}

internal fun failedShare(reason: String) = handoffResult("failed", failure = reason)

private fun handoffResult(status: String, rejected: Boolean = false, failure: String? = null) = ToolResult(
    buildJsonObject {
        put("status", status)
        put("candidates", JsonNull)
        if (failure != null) put("reason", failure)
    },
    error = failure,
    rejected = rejected,
)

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
    private data class Find(
        val action: String,
        val url: String? = null,
        val mimeType: String? = null,
        val arguments: JsonObject? = null,
    )

    @Serializable
    private data class App(val packageName: String, val label: String)

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class Result(
        val status: UrlStatus,
        val candidates: List<App>? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val reason: String? = null,
    )

    fun install(tools: HostTools, documents: DocumentTools?) {
        tools.register(
            FIND_APPS,
            "Find eligible Target Apps for open_url, share_text, compose_email, compose_sms, dial, open_map, " +
                "pick_content, open_document, or create_document. For open_url, supply the exact URL. " +
                "For actions that handle files, supply the MIME type. For a registered action, supply its typed arguments " +
                "as an arguments object.",
            """
            {
              "type":"object",
              "properties":{
                "action":{"type":"string"},
                "url":{"anyOf":[{"type":"string"},{"type":"null"}]},
                "mimeType":{"anyOf":[{"type":"string"},{"type":"null"}]},
                "arguments":{"anyOf":[{"type":"object"},{"type":"null"}]}
              },
              "required":["action"],
              "additionalProperties":false
            }
            """.trimIndent(),
        ) { input ->
            val query = try {
                Json.decodeFromJsonElement(Find.serializer(), input)
            } catch (_: IllegalArgumentException) {
                throw ToolFailure("Invalid arguments")
            }
            handoffJson.encodeToJsonElement(Result.serializer(), find(query, tools, documents))
        }
        tools.register<OpenUrl, Result>(
            OPEN_URL,
            "Open an HTTP or HTTPS URL. URLs other than fixed pages and exact User-provided links require " +
                "one-time approval. suggestedApp can only preselect an eligible app. " +
                "Ask the User to confirm any outcome that later work depends on.",
        ) { Result(openUrl(it)) }
        tools.registerHandoff<ShareText>(HandoffAction.ShareText, "Open an app with text to share.", ShareText::handoff)
        tools.register<ShareFile, Result>(HandoffAction.ShareFile.toolName,
            "Share a file registered in this Conversation. Supply only its File ID. " +
                "The User must approve a read-only copy for the selected app. Ask the User to confirm any outcome " +
                "that later work depends on.") { shareFile(it, tools.files()) }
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

    private suspend fun find(input: Find, tools: HostTools, documents: DocumentTools?): Result {
        val task = checkNotNull(coroutineContext[HostUiCall]).task
        val request = task.initial.request
        if (!request.permitsIntegration(input.action)) {
            return Result(UrlStatus.Unavailable)
        }
        val integration = tools.appIntegration(input.action)
        if (integration != null) {
            integrationScope(request, integration)?.let { return Result(it) }
            val handoff = integration.handoff(input.arguments ?: return Result(UrlStatus.Rejected))
                ?: return Result(UrlStatus.Rejected)
            return available(candidates(request, handoff.name, handoff.intent,
                task.checkpoint.targetFor(handoff.name), handoff.candidatePackages))
        }
        val action = HandoffAction.entries.firstOrNull { it.toolName == input.action }
        if (action == null) {
            val found = documents?.find(input.action, input.mimeType) ?: return Result(UrlStatus.Unavailable)
            return Result(found.first, found.second?.map { App(it.packageName, it.label) })
        }
        if (outsideTargetScope(request, input.action)) return Result(UrlStatus.Rejected)
        val intent = when (action) {
            HandoffAction.OpenUrl -> {
                val url = input.url?.let(::webUrl) ?: return Result(UrlStatus.Rejected)
                action.intent(url)
            }
            HandoffAction.ShareFile -> {
                val mime = input.mimeType?.takeIf(mimeTypePattern::matches) ?: return Result(UrlStatus.Rejected)
                action.intent().setType(mime)
            }
            else -> action.intent()
        }
        return available(candidates(request, input.action, intent, task.checkpoint.targetFor(input.action)))
    }

    private fun available(candidates: List<UrlCandidate>): Result {
        val apps = candidates.distinctBy { it.packageName }.map { App(it.packageName, it.label) }
        return if (apps.isEmpty()) Result(UrlStatus.Unavailable) else Result(UrlStatus.Available, apps)
    }

    private fun integrationScope(request: TaskRequest, integration: RegisteredAppIntegration): UrlStatus? {
        val name = integration.name
        if (!request.permitsIntegration(name)) return UrlStatus.Unavailable
        if (outsideTargetScope(request, name)) return UrlStatus.Rejected
        val selected = request.targetApps[name]
        if (selected != null && selected !in integration.candidatePackages) return UrlStatus.Unavailable
        if (request.allowedApps?.none(integration.candidatePackages::contains) == true) return UrlStatus.Unavailable
        return null
    }

    suspend fun openIntegration(integration: RegisteredAppIntegration, arguments: JsonObject): JsonElement {
        val request = checkNotNull(coroutineContext[HostUiCall]).task.initial.request
        val status = integrationScope(request, integration) ?: run {
            integration.handoff(arguments)?.let { open(it) } ?: UrlStatus.Rejected
        }
        return handoffJson.encodeToJsonElement(Result.serializer(), Result(status))
    }

    private suspend fun openUrl(input: OpenUrl): UrlStatus {
        val request = checkNotNull(coroutineContext[HostUiCall]).task.initial.request
        val fixed = input.url in fixedUrls || input.url in request.directUrls
        if (!fixed && input.url.length > MAX_TRANSFER_LENGTH) return UrlStatus.Rejected
        val uri = webUrl(input.url) ?: return UrlStatus.Rejected
        val action = HandoffAction.OpenUrl
        return open(Handoff(action, action.intent(uri), listOf("URL" to input.url), input, fixed))
    }

    private suspend fun shareFile(input: ShareFile, files: ConversationFiles): Result {
        val action = HandoffAction.ShareFile
        val request = checkNotNull(coroutineContext[HostUiCall]).task.initial.request
        if (!request.permitsIntegration(action.toolName) || outsideTargetScope(request, action.toolName)) {
            return Result(UrlStatus.Rejected)
        }
        val ref = files.reference(input.fileId) ?: return Result(UrlStatus.Unavailable, reason = "file_unavailable")
        val snapshot = SharedFile(context, files, ref, request.limits.maxSharedFileBytes)
        return try {
            val fields = snapshot.prepare()
            when (val status = open(Handoff(action, action.intent().setType(ref.mimeType), fields, input), snapshot)) {
                UrlStatus.Failed -> throw ShareFailure("launch_failed")
                UrlStatus.Rejected -> throw DataTransferRejected()
                else -> Result(status)
            }
        } catch (failure: ShareFailure) {
            if (failure.status == UrlStatus.Failed) throw failure
            Result(failure.status, reason = failure.reason)
        } finally {
            snapshot.discardIfUndelivered()
        }
    }

    private suspend fun open(handoff: Handoff, snapshot: SharedFile? = null): UrlStatus {
        val call = checkNotNull(coroutineContext[HostUiCall])
        val task = call.task
        val request = task.initial.request
        val action = handoff.name
        if (!request.permitsIntegration(action) || outsideTargetScope(request, action)) return UrlStatus.Rejected
        if (!handoff.fixedUrl && handoff.fields.any { !Charsets.UTF_8.newEncoder().canEncode(it.second) }) {
            return UrlStatus.Rejected
        }
        val key = handoff.rejectionKey(snapshot?.ref?.id)
        if (key in task.checkpoint.rejectedTransfers) throw DataTransferRejected()
        task.declinedHandoffs[key]?.let { return it }
        fun declined(status: UrlStatus): UrlStatus {
            task.declinedHandoffs[key] = status
            return status
        }

        fun candidates(locked: UrlTarget?) =
            candidates(request, action, handoff.intent, locked, handoff.candidatePackages)
        val notify = { notifyForeground(call, action) }
        val eligible = candidates(task.checkpoint.targetFor(action)).distinctBy { it.packageName }
        val target = when (eligible.size) {
            0 -> return UrlStatus.Unavailable
            1 -> eligible.single()
            else -> call.targetPrompt<UrlCandidate>(HostUiKind.AppSelection, notify) { activity, reply ->
                chooseTargetApp(activity, hostLabel(), handoff.description, eligible, handoff.proposal.suggestedApp, reply,
                    prompt = if (action == OPEN_URL) "Choose which app receives this link."
                    else "Choose which app handles this request.")
            }.value ?: return declined(UrlStatus.Cancelled)
        }
        val identity = target.identity
        task.lockHandoffTarget(action, identity)
        if (candidates(identity).isEmpty()) return UrlStatus.Unavailable
        if (!authorizations.allowsTargetApp(target, task.id)) {
            val choice = withTimeoutOrNull(request.approvalTimeoutMillis) {
                call.targetPrompt<ApprovalScope>(HostUiKind.TargetAppGrant, notify) { activity, reply ->
                    grantTargetApp(activity, hostLabel(), handoff.description, target, reply)
                }
            }?.value ?: return declined(UrlStatus.Rejected)
            if (candidates(identity).isEmpty()) return UrlStatus.Unavailable
            authorizations.rememberTargetApp(target, choice, task.id, action)
        }

        while (true) {
            val takeover = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, notify) { activity, reply ->
                confirmTargetTakeover(activity, hostLabel(), handoff.description, target, reply,
                    prompt = if (action == OPEN_URL) "Switch to this app and open the link?"
                    else "Switch to this app?")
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
            snapshot?.recheck()
            val status = authorizations.withTargetGrant(target, task.id) {
                when {
                    call.ui.current() !== takeover.screen -> null
                    candidates(identity).isEmpty() -> UrlStatus.Unavailable
                    else -> {
                        coroutineContext.ensureActive()
                        val intent = snapshot?.dispatchIntent(handoff.intent) ?: handoff.intent
                        launch(takeover.screen.activity, intent, target).also {
                            if (it == UrlStatus.Unconfirmed) {
                                snapshot?.handedOff()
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

    private fun Handoff.rejectionKey(fileId: String?): String {
        val data = when {
            fileId != null -> listOf(fileId)
            candidatePackages != null -> fields.flatMap { (key, value) -> listOf(key, value) }
            else -> fields.map { it.second }
        }
        val transfer = Json.encodeToString(listOf(name) + data)
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(transfer.toByteArray()))
    }

    private fun candidates(
        request: TaskRequest,
        action: String,
        intent: Intent,
        locked: UrlTarget?,
        registeredPackages: Set<String>? = null,
    ): List<UrlCandidate> {
        val selected = request.targetApps[action]
        if (registeredPackages == null) return targetCandidates(context, intent, request.allowedApps, selected, locked)
        val allowed = request.allowedApps?.intersect(registeredPackages) ?: registeredPackages
        if (allowed.isEmpty() || (locked != null && locked.packageName !in allowed)) return emptyList()
        return targetCandidates(context, intent, allowed, selected ?: allowed.singleOrNull(), locked)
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

    private fun notifyForeground(call: HostUiCall, action: String): () -> Unit =
        notifyTargetForeground(context, call.task.id, if (action == OPEN_URL)
            "Review your pending request to open a link." else "Review your pending app handoff.")
}
