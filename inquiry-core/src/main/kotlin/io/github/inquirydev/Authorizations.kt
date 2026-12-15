package io.github.inquirydev

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** A remembered Host Tool Approval or Target App Grant. A null Task ID means Always. */
@Serializable
@ConsistentCopyVisibility
data class Authorization internal constructor(
    val id: String,
    val toolName: String,
    val taskId: String?,
    internal val approvalKey: String,
    val targetPackage: String? = null,
) {
    val scope: ApprovalScope get() = if (taskId == null) ApprovalScope.Always else ApprovalScope.Task
}

class Authorizations private constructor(
    private val file: File?,
    private val targetFile: File?,
    private val live: MutableMap<String, Authorization>,
    private val memory: Memory,
) {
    internal constructor(directory: File?) :
        this(directory?.resolve("host-approvals.json"), null, mutableMapOf(), Memory())

    private class Memory(var approvals: List<Authorization> = emptyList())

    internal fun forTargetApps(directory: File?) =
        if (directory == null) this
        else Authorizations(file, directory.resolve("inquiry-target-app-grants.json"), live, memory)

    suspend fun list(): List<Authorization> = access {
        (read(file) + savedTargets() + live.values.filter { it.targetPackage == null || targetFile != null })
            .distinctBy { it.id }
    }

    suspend fun revoke(id: String): Boolean = access {
        var removed = false
        if (live[id]?.let { it.targetPackage == null || targetFile != null } == true) {
            live.remove(id)
            removed = true
        }
        val saved = read(file)
        if (saved.any { it.id == id }) {
            write(file, saved.filterNot { it.id == id })
            removed = true
        }
        val targets = savedTargets()
        if (targets.any { it.id == id }) {
            write(checkNotNull(targetFile), targets.filterNot { it.id == id })
            removed = true
        }
        removed
    }

    internal suspend fun allows(entry: HostTools.Entry, taskId: String): Boolean =
        entry.approval.maximum != ApprovalScope.Once && access {
            live.values.any {
                it.targetPackage == null && it.taskId == taskId && it.approvalKey == entry.approvalKey
            } || (entry.approval.maximum == ApprovalScope.Always && read(file).any { it.approvalKey == entry.approvalKey })
        }

    internal suspend fun endTask(taskId: String) {
        lock.withLock {
            live.values.removeAll { it.taskId == taskId }
            // Task-scoped target grants persist only so a restarted process can
            // re-check them for the resumed Task; ending the Task removes them.
            val saved = read(file)
            if (saved.any { it.taskId == taskId }) {
                write(file, saved.filterNot { it.taskId == taskId })
            }
        }
    }

    internal suspend fun remember(
        request: ApprovalRequest,
        scope: ApprovalScope,
        taskId: String,
        entry: HostTools.Entry,
    ) {
        if (scope == ApprovalScope.Once) return
        access {
            if (scope == ApprovalScope.Task) {
                live[request.id] = Authorization(request.id, request.toolName, taskId, entry.approvalKey)
                return@access
            }
            val grant = Authorization(request.id, request.toolName, null, entry.approvalKey)
            val saved = read(file).filterNot { it.toolName == grant.toolName }
            write(file, saved + grant)
        }
    }

    internal suspend fun allowsTargetApp(target: UrlCandidate, taskId: String) =
        access { hasTargetGrant(target, taskId) }

    /**
     * Persist this Task's live target grant(s) for [targetPackage] beside the Task
     * records, only while a sensitive handoff is pending, so the restarted process can
     * re-check the same Grant before continuing. endTask/revoke remove them again.
     */
    internal suspend fun persistTaskTargetGrants(taskId: String, targetPackage: String) {
        if (file == null) return
        access {
            val grants = live.values.filter {
                it.taskId == taskId && it.scope == ApprovalScope.Task && it.targetPackage == targetPackage
            }
            grants.forEach { grant -> write(file, read(file).filterNot { it.id == grant.id } + grant) }
        }
    }

    internal suspend fun rememberTargetApp(
        target: UrlCandidate,
        scope: ApprovalScope,
        taskId: String,
        toolName: String,
    ) = access {
        check(scope == ApprovalScope.Task || scope == ApprovalScope.Always)
        val id = UUID.randomUUID().toString()
        val grant = Authorization(id, toolName, taskId.takeIf { scope == ApprovalScope.Task },
            target.installationKey, target.packageName)
        if (scope == ApprovalScope.Task) {
            live[id] = grant
        } else {
            val saved = savedTargets().filterNot { it.targetPackage == target.packageName }
            write(checkNotNull(targetFile), saved + grant)
        }
    }

    /** Serialize the final authorization check and dispatch against revocation. */
    internal suspend fun <T : Any> withTargetGrant(target: UrlCandidate, taskId: String, launch: suspend () -> T): T? =
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (!hasTargetGrant(target, taskId)) return@withLock null
                withContext(Dispatchers.Main.immediate) {
                    currentCoroutineContext().ensureActive()
                    launch()
                }
            }
        }

    private fun hasTargetGrant(target: UrlCandidate, taskId: String): Boolean {
        fun matches(grant: Authorization) =
            grant.targetPackage == target.packageName && grant.approvalKey == target.installationKey
        return live.values.any { it.taskId == taskId && matches(it) } ||
            read(file).any { it.taskId == taskId && matches(it) } || savedTargets().any(::matches)
    }

    private fun savedTargets() = targetFile?.let(::read).orEmpty()

    // Complete the critical section on IO even if the calling screen has paused.
    private suspend fun <T> access(block: () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { block() } }

    private fun read(source: File?): List<Authorization> {
        if (source == null) return memory.approvals
        return try {
            if (source.exists()) Json.decodeFromString<List<Authorization>>(source.readText()) else emptyList()
        } catch (error: SerializationException) {
            throw IOException("Unreadable saved approvals", error)
        }
    }

    private fun write(target: File?, grants: List<Authorization>) {
        if (target == null) {
            memory.approvals = grants
            return
        }
        val pending = target.resolveSibling("${target.nameWithoutExtension}.tmp")
        try {
            pending.writeText(Json.encodeToString(grants))
            Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE)
        } catch (error: IOException) {
            throw TaskRecords.WriteFailure(error)
        } finally {
            pending.delete()
        }
    }

    // Reopened Inquiry instances in the same process must see each other's updates.
    private companion object {
        val lock = Mutex()
    }
}
