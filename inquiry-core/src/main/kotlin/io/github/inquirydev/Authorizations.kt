package io.github.inquirydev

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** A remembered Host Tool approval. A null Task ID means Always. */
@Serializable
@ConsistentCopyVisibility
data class Authorization internal constructor(
    val id: String,
    val toolName: String,
    val taskId: String?,
    internal val approvalKey: String,
) {
    val scope: ApprovalScope get() = if (taskId == null) ApprovalScope.Always else ApprovalScope.Task
}

class Authorizations internal constructor(directory: File?) {
    private val file = directory?.resolve("host-approvals.json")
    private val live = mutableMapOf<String, Authorization>()
    private var memory = emptyList<Authorization>()

    suspend fun list(): List<Authorization> = lock.withLock { read() + live.values }

    suspend fun revoke(id: String): Boolean = lock.withLock {
        if (live.remove(id) != null) return@withLock true
        val saved = read()
        if (saved.none { it.id == id }) return@withLock false
        write(saved.filterNot { it.id == id })
        true
    }

    internal suspend fun allows(entry: HostTools.Entry, taskId: String): Boolean =
        entry.approval.maximum != ApprovalScope.Once && lock.withLock {
            live.values.any { it.taskId == taskId && it.approvalKey == entry.approvalKey } ||
                (entry.approval.maximum == ApprovalScope.Always && read().any { it.approvalKey == entry.approvalKey })
        }

    internal suspend fun endTask(taskId: String) {
        lock.withLock { live.values.removeAll { it.taskId == taskId } }
    }

    internal suspend fun remember(
        request: ApprovalRequest,
        scope: ApprovalScope,
        taskId: String,
        entry: HostTools.Entry,
    ) {
        if (scope == ApprovalScope.Once) return
        lock.withLock {
            if (scope == ApprovalScope.Task) {
                live[request.id] = Authorization(request.id, request.toolName, taskId, entry.approvalKey)
                return@withLock
            }
            val grant = Authorization(request.id, request.toolName, null, entry.approvalKey)
            val saved = read().filterNot { it.toolName == grant.toolName }
            write(saved + grant)
        }
    }

    private suspend fun read(): List<Authorization> {
        val source = file ?: return memory
        return withContext(Dispatchers.IO) {
            try {
                if (source.exists()) Json.decodeFromString<List<Authorization>>(source.readText()) else emptyList()
            } catch (error: SerializationException) {
                throw IOException("Unreadable saved approvals", error)
            }
        }
    }

    private suspend fun write(grants: List<Authorization>) {
        val target = file
        if (target == null) {
            memory = grants
            return
        }
        withContext(Dispatchers.IO) {
            val pending = target.resolveSibling("host-approvals.tmp")
            try {
                pending.writeText(Json.encodeToString(grants))
                Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE)
            } catch (error: IOException) {
                throw TaskRecords.WriteFailure(error)
            } finally {
                pending.delete()
            }
        }
    }

    // Reopened Inquiry instances in the same process must see each other's updates.
    private companion object {
        val lock = Mutex()
    }
}
