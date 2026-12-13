package io.github.inquirydev

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Only Task data crosses this boundary. Factories, UI objects and exceptions stay in memory. */
internal class TaskRecords(private val directory: File?) {
    val authorizations = Authorizations(directory)
    val traces = Traces(directory?.resolve("traces"))

    class WriteFailure(cause: IOException) : IOException(cause)

    private val memory = ConcurrentHashMap<String, TaskRecord>()
    private val deletedSuccessors = mutableSetOf<String>()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun unfinished(): List<TaskRecord> {
        val saved = if (directory == null) {
            memory.values.filter { it.result == null }
        } else withContext(Dispatchers.IO) {
            directory.listFiles().orEmpty().mapNotNull { file ->
                if (file.extension != "json") return@mapNotNull null
                read(file.nameWithoutExtension)?.takeIf { it.result == null }
            }
        }
        return saved.sortedBy { it.queueOrder }
    }

    // The child record itself is the commit point. A deterministic successor ID avoids
    // a second write to a head index that could be lost between saves.
    private fun successor(id: String) = UUID.nameUUIDFromBytes("follow-up/$id".toByteArray()).toString()

    suspend fun append(
        id: String,
        request: TaskRequest,
        order: Long?,
        start: suspend (TaskRecord) -> TaskHandle,
    ): FollowUpResult =
        withContext(Dispatchers.IO) {
            if (read(id) == null) return@withContext FollowUpResult.Unavailable
            withConversationLock {
                val parent = read(id) ?: return@withConversationLock FollowUpResult.Unavailable
                if (parent.result == null) return@withConversationLock FollowUpResult.Unfinished
                appendLocked(parent, request, order, start)
            }
        }

    private suspend fun <T> withConversationLock(action: suspend () -> T): T = appendLock.withLock {
        if (directory == null) return@withLock action()
        RandomAccessFile(directory.resolve("conversation.lock"), "rw").use { file ->
            file.channel.lock().use { action() }
        }
    }

    private suspend fun appendLocked(
        parent: TaskRecord,
        request: TaskRequest,
        order: Long?,
        start: suspend (TaskRecord) -> TaskHandle,
    ): FollowUpResult {
        var latest = parent
        while (true) {
            val next = successor(latest.id)
            val missing = if (directory == null) !memory.containsKey(next) && next !in deletedSuccessors
                else Files.notExists(directory.resolve("$next.json").toPath())
            if (missing) break
            val child = read(next) ?: return FollowUpResult.Unavailable
            if (child.previousTaskId != latest.id || child.conversationId != parent.conversationId) {
                return FollowUpResult.Unavailable
            }
            latest = child
        }
        if (latest.id != parent.id) return FollowUpResult.NotLatest(latest.id)
        val child = TaskRecord(
            successor(parent.id), request,
            conversationId = parent.conversationId, previousTaskId = parent.id,
        )
        return withContext(NonCancellable) {
            save(child.copy(queueOrder = order))
            FollowUpResult.Started(start(child))
        }
    }

    private companion object {
        val appendLock = Mutex()
        const val DELETED_SUCCESSOR = "{\"deletedSuccessor\":true}"
        // Windows cannot always replace an open record. Serialize only the read and rename,
        // across all Inquiry instances, leaving encoding and temporary writes outside.
        val fileAccess = Any()
    }

    suspend fun read(id: String): TaskRecord? {
        if (directory == null) return memory[id]
        if (!id.matches(Regex("[0-9a-f-]{36}"))) return null
        return withContext(Dispatchers.IO) {
            val file = directory.resolve("$id.json")
            try {
                val contents = synchronized(fileAccess) {
                    if (!file.isFile) return@withContext null
                    file.readText()
                }
                json.decodeFromString<TaskRecord>(contents).takeIf { it.id == id }
            } catch (_: IOException) {
                null
            } catch (_: SerializationException) {
                null
            }
        }
    }

    suspend fun delete(id: String): Boolean = withContext(Dispatchers.IO) {
        if (read(id)?.result == null) return@withContext false
        try {
            deleteFinished(id)
        } catch (_: IOException) {
            false
        }
    }

    private suspend fun deleteFinished(id: String): Boolean =
        withConversationLock {
            val record = read(id) ?: return@withConversationLock false
            val next = successor(id)
            val hasSuccessor = if (directory == null) memory.containsKey(next) else {
                val child = directory.resolve("$next.json")
                synchronized(fileAccess) {
                    !Files.notExists(child.toPath()) && child.readText() != DELETED_SUCCESSOR
                }
            }
            if (record.result == null || hasSuccessor) return@withConversationLock false
            withContext(NonCancellable) erase@{
                if (!traces.deleteForTask(id)) return@erase false
                // Preserve the occupied successor ID while erasing all Task data.
                // The same file remains the append commit point across process restarts.
                if (directory == null) {
                    if (record.previousTaskId != null) deletedSuccessors.add(id)
                    memory.remove(id) != null
                } else if (record.previousTaskId != null) {
                    replace(id, DELETED_SUCCESSOR)
                    true
                } else {
                    synchronized(fileAccess) { directory.resolve("$id.json").delete() }
                }
            }
        }

    suspend fun save(record: TaskRecord) {
        if (directory == null) {
            memory[record.id] = record
            return
        }
        withContext(Dispatchers.IO) { replace(record.id, json.encodeToString(record)) }
    }

    private fun replace(id: String, contents: String) {
        val store = checkNotNull(directory)
        store.mkdirs()
        val target = store.resolve("$id.json")
        val pending = store.resolve("$id.tmp")
        try {
            pending.writeText(contents)
            synchronized(fileAccess) { Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE) }
        } catch (error: IOException) {
            throw WriteFailure(error)
        } finally {
            pending.delete()
        }
    }
}
