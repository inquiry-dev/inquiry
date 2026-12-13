package io.github.inquirydev

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

internal class DocumentTools(private val context: Context, private val authorizations: Authorizations) {
    private enum class Action(val tool: String, val intent: String, val description: String) {
        Pick("pick_content", Intent.ACTION_GET_CONTENT, "Pick one item to import into this Conversation"),
        Open("open_document", Intent.ACTION_OPEN_DOCUMENT, "Open one existing document"),
        Create("create_document", Intent.ACTION_CREATE_DOCUMENT, "Create a destination document"),
    }

    @Serializable
    private data class Select(val mimeType: String, val suggestedApp: String? = null)

    @Serializable
    private data class Create(val mimeType: String, val name: String, val suggestedApp: String? = null)

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class Result(
        val status: UrlStatus,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val file: FileRef? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val contentWritten: Boolean? = null,
    )

    fun install(tools: HostTools) {
        tools.register<Select, Result>(Action.Pick.tool, "${Action.Pick.description}. Returns FileRef metadata.") {
            select(Action.Pick, it.mimeType, null, it.suggestedApp, tools.files())
        }
        tools.register<Select, Result>(Action.Open.tool, "${Action.Open.description}. Returns FileRef metadata.") {
            select(Action.Open, it.mimeType, null, it.suggestedApp, tools.files())
        }
        tools.register<Create, Result>(
            Action.Create.tool, "${Action.Create.description}. Use a filename without directory components. " +
                "Returns a FileRef for the destination with contentWritten=false.",
        ) { select(Action.Create, it.mimeType, it.name, it.suggestedApp, tools.files()) }
    }

    suspend fun pickFile(mimeType: String, files: ConversationFiles): FileRef? {
        val task = checkNotNull(coroutineContext[HostUiCall]).task
        if (Action.Pick.tool in task.initial.request.disabledHostTools) throw ToolRejection()
        val result = select(Action.Pick, mimeType, null, null, files)
        return when (result.status) {
            UrlStatus.Completed -> checkNotNull(result.file)
            UrlStatus.Cancelled -> null
            UrlStatus.Rejected -> throw ToolRejection()
            UrlStatus.Unavailable -> throw ToolFailure("Document picker is unavailable")
            else -> throw ToolFailure("Could not import the selected document")
        }
    }

    suspend fun find(name: String, mimeType: String?): Pair<UrlStatus, List<UrlCandidate>?>? {
        val action = Action.entries.firstOrNull { it.tool == name } ?: return null
        val task = checkNotNull(coroutineContext[HostUiCall]).task
        val request = task.initial.request
        if (outsideTargetScope(request, action.tool) || mimeType == null || !allowedMime(action, mimeType)) {
            return UrlStatus.Rejected to null
        }
        val candidates = candidates(task, action, pickerIntent(action, mimeType, null))
        return if (candidates.isEmpty()) UrlStatus.Unavailable to null else UrlStatus.Available to candidates
    }

    private suspend fun select(
        action: Action,
        mimeType: String,
        name: String?,
        suggestedApp: String?,
        files: ConversationFiles,
    ): Result {
        val call = checkNotNull(coroutineContext[HostUiCall])
        val task = call.task
        val request = task.initial.request
        if (outsideTargetScope(request, action.tool) || !allowedMime(action, mimeType) ||
            (action == Action.Create && (name == null || !isDocumentName(name)))
        ) return Result(UrlStatus.Rejected)
        if (action.tool in task.rejectedDocumentGrants) return Result(UrlStatus.Rejected)

        val intent = pickerIntent(action, mimeType, name)
        val details = listOfNotNull("${action.description} ($mimeType)", name).joinToString("\n")
        val notify = { notifyTargetForeground(context, task.id, "Review your pending document request.") }
        val host = context.applicationInfo.loadLabel(context.packageManager).toString()
        val eligible = candidates(task, action, intent)
        val target = when (eligible.size) {
            0 -> return Result(UrlStatus.Unavailable)
            1 -> eligible.single()
            else -> call.targetPrompt<UrlCandidate>(HostUiKind.AppSelection, notify) { activity, reply ->
                chooseTargetApp(activity, host, details, eligible, suggestedApp, reply,
                    prompt = "Choose which app handles this document request.")
            }.value ?: return Result(UrlStatus.Cancelled)
        }
        task.lockDocumentTarget(action.tool, target.identity)
        if (candidates(task, action, intent).isEmpty()) return Result(UrlStatus.Unavailable)
        if (!authorizations.allowsTargetApp(target, task.id)) {
            val grant = withTimeoutOrNull(request.approvalTimeoutMillis) {
                call.targetPrompt<ApprovalScope>(HostUiKind.TargetAppGrant, notify) { activity, reply ->
                    grantTargetApp(activity, host, details, target, reply)
                }
            }?.value
            if (grant == null) {
                task.rejectedDocumentGrants.add(action.tool)
                return Result(UrlStatus.Rejected)
            }
            if (candidates(task, action, intent).isEmpty()) return Result(UrlStatus.Unavailable)
            authorizations.rememberTargetApp(target, grant, task.id, action.tool)
        }

        while (true) {
            val takeover = call.targetPrompt<Unit>(HostUiKind.ScreenTakeover, notify) { activity, reply ->
                confirmTargetTakeover(activity, host, details, target, reply,
                    prompt = "Switch to this app for the document request?")
            }
            if (takeover.value == null) return Result(UrlStatus.Cancelled)
            val result = withContext(Dispatchers.Main.immediate) {
                var picker: PendingDocumentPicker? = null
                try {
                    val handoff = call.waitForUser(HostUiKind.FileSelection) { pending ->
                        if (call.ui.current() !== takeover.screen) return@waitForUser null
                        val active = PendingDocumentPicker(pending.id).also { picker = it }
                        dispatch(call, action, intent, target, takeover.screen.activity, active)
                    }
                    when (handoff) {
                        null -> null
                        is Handoff.Stopped -> Result(handoff.status)
                        is Handoff.Returned -> finishSelection(call, action, intent, target, handoff.reply, files)
                    }
                } finally {
                    picker?.close()
                }
            }
            if (result != null) return result
        }
    }

    private sealed interface Handoff {
        data class Stopped(val status: UrlStatus) : Handoff
        data class Returned(val reply: PickerReply) : Handoff
    }

    private suspend fun dispatch(
        call: HostUiCall,
        action: Action,
        intent: Intent,
        target: UrlCandidate,
        host: Activity,
        picker: PendingDocumentPicker,
    ): Handoff {
        try {
            coroutineContext.ensureActive()
            host.startActivity(Intent(host, DocumentPickerActivity::class.java)
                .putExtra(DocumentPickerActivity.DocumentPickerRequest, picker.id))
            val relay = coroutineScope {
                val ready = async { picker.activity.filterNotNull().first() }
                try {
                    select<DocumentPickerActivity?> {
                        ready.onAwait { it }
                        picker.result.onAwait { null }
                    }
                } finally {
                    ready.cancel()
                }
            } ?: return Handoff.Stopped(UrlStatus.Failed)
            val dispatched = authorizations.withTargetGrant(target, call.task.id) {
                when {
                    candidates(call.task, action, intent).isEmpty() -> UrlStatus.Unavailable
                    !relay.canDispatch() -> UrlStatus.Cancelled
                    else -> {
                        coroutineContext.ensureActive()
                        relay.dispatch(Intent(intent).setComponent(target.component))
                        UrlStatus.Available
                    }
                }
            } ?: return Handoff.Stopped(UrlStatus.Rejected)
            if (dispatched != UrlStatus.Available) return Handoff.Stopped(dispatched)
            return Handoff.Returned(picker.result.await())
        } catch (_: ActivityNotFoundException) {
            return Handoff.Stopped(UrlStatus.Unavailable)
        } catch (_: SecurityException) {
            return Handoff.Stopped(UrlStatus.Failed)
        }
    }

    private suspend fun finishSelection(
        call: HostUiCall,
        action: Action,
        intent: Intent,
        target: UrlCandidate,
        reply: PickerReply,
        files: ConversationFiles,
    ): Result {
        if (reply.code == Activity.RESULT_CANCELED) return Result(UrlStatus.Cancelled)
        if (candidates(call.task, action, intent).isEmpty()) return Result(UrlStatus.Unavailable)
        if (!authorizations.allowsTargetApp(target, call.task.id)) return Result(UrlStatus.Rejected)
        val data = reply.data ?: return Result(UrlStatus.Failed)
        val uri = data.data ?: return Result(UrlStatus.Failed)
        if (reply.code != Activity.RESULT_OK || uri.scheme != ContentResolver.SCHEME_CONTENT ||
            uri.authority.isNullOrBlank() ||
            data.clipData?.let { it.itemCount != 1 || it.getItemAt(0).uri != uri } == true
        ) return Result(UrlStatus.Failed)
        return withContext(Dispatchers.IO) { accept(action, checkNotNull(intent.type), uri, data.flags, files) }
    }

    private suspend fun accept(
        action: Action, requestedType: String, uri: Uri, flags: Int, files: ConversationFiles,
    ): Result {
        val resolver = context.contentResolver
        return try {
            val mode = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                (if (action == Action.Create) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            if (flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) return Result(UrlStatus.Failed)
            if (action != Action.Pick &&
                flags and (mode or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) !=
                (mode or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            ) return Result(UrlStatus.Failed)
            val type = resolver.getType(uri) ?: requestedType.takeUnless { it == "*/*" } ?: "application/octet-stream"
            if (!type.matches(mimeTypePattern) ||
                !ClipDescription.compareMimeTypes(Intent.normalizeMimeType(type), requestedType)
            ) return Result(UrlStatus.Failed)
            val (name, size) = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use "file" to null
                val display = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val length = cursor.getColumnIndex(OpenableColumns.SIZE)
                (if (display >= 0) cursor.getString(display) else null)
                    ?.takeIf(::isDocumentName).orEmpty().ifEmpty { "file" } to
                    (if (length >= 0 && !cursor.isNull(length)) cursor.getLong(length).takeIf { it >= 0 } else null)
            } ?: ("file" to null)
            val ref = if (action == Action.Pick) {
                ExternalFile.Document(uri.toString()).open(resolver).use { input ->
                    files.create(name, type) { output -> input.copyTo(output) }
                }
            } else {
                files.registerSelection(uri, name, type, size, mode)
            }
            Result(UrlStatus.Completed, ref, contentWritten = false.takeIf { action == Action.Create })
        } catch (_: Exception) {
            coroutineContext.ensureActive()
            Result(UrlStatus.Failed)
        }
    }

    private fun candidates(task: TaskHandle, action: Action, intent: Intent): List<UrlCandidate> {
        val request = task.initial.request
        return targetCandidates(context, intent, request.allowedApps, request.targetApps[action.tool],
            task.checkpoint.documentTargets[action.tool]).distinctBy { it.packageName }
    }

    private fun pickerIntent(action: Action, mimeType: String, name: String?) =
        Intent(action.intent).addCategory(Intent.CATEGORY_OPENABLE).setType(Intent.normalizeMimeType(mimeType)).apply {
            if (name != null) putExtra(Intent.EXTRA_TITLE, name)
        }

    private fun allowedMime(action: Action, mime: String): Boolean = mime.length <= 127 &&
        (mime.matches(mimeTypePattern) || action != Action.Create && (mime == "*/*" ||
            (mime.endsWith("/*") && "${mime.substringBefore('/')}/any".matches(mimeTypePattern))))
}

internal fun isDocumentName(name: String): Boolean =
    name.isNotBlank() && name.length <= 255 && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() ||
            Character.getType(it) == Character.FORMAT.toInt() }
