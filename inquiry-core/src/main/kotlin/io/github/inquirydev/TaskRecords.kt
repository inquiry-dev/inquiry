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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Only Task data crosses this boundary. Factories, UI objects and exceptions stay in memory. */
internal class TaskRecords(private val directory: File?) {
    val authorizations = Authorizations(directory)
    val traces = Traces(directory?.resolve("traces"))
    val files = ConversationFileStore(directory)

    class WriteFailure(cause: IOException) : IOException(cause)

    private val memory = ConcurrentHashMap<String, SavedTask>()
    private val deletedSuccessors = mutableSetOf<String>()
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun allSaved(): List<SavedTask> =
        if (directory == null) {
            memory.values.toList()
        } else withContext(Dispatchers.IO) {
            directory.listFiles().orEmpty().mapNotNull { file ->
                if (file.extension != "json") return@mapNotNull null
                readSaved(file.nameWithoutExtension)
            }
        }

    private suspend fun all(): List<TaskRecord> = allSaved().map { it.record }

    suspend fun unfinishedSaved(): List<SavedTask> =
        allSaved().filter { it.record.result == null }.sortedBy { it.record.queueOrder }

    suspend fun unfinished(): List<TaskRecord> = unfinishedSaved().map { it.record }

    suspend fun hasConversation(id: String): Boolean =
        isFileId(id) && read(id)?.let { it.conversationId == id && it.previousTaskId == null } == true

    // Call under the Conversation lock after checking that no retained Task needs these records.
    suspend fun deleteHistory(conversationId: String) = withContext(NonCancellable) {
        files.close(conversationId)
        // Remove the root last so a failed deletion can be retried with the same ID.
        val ids = all().filter { it.conversationId == conversationId }.map { it.id }
        for (id in ids.filter { it != conversationId } + conversationId) {
            if (!traces.deleteForTask(id)) throw IOException("Could not delete Task Trace")
            removeRecord(id)
        }
        files.forget(conversationId)
    }

    // The child record itself is the commit point. A deterministic successor ID avoids
    // a second write to a head index that could be lost between saves.
    private fun successor(id: String) = UUID.nameUUIDFromBytes("follow-up/$id".toByteArray()).toString()

    suspend fun append(
        id: String,
        request: TaskRequest,
        order: Long?,
        start: suspend (TaskRecord) -> TaskHandle,
    ): FollowUpResult {
        if (read(id) == null) return FollowUpResult.Unavailable
        return withConversationLock {
            val parent = read(id) ?: return@withConversationLock FollowUpResult.Unavailable
            if (!isFileId(parent.conversationId) || files.isClosed(parent.conversationId)) {
                return@withConversationLock FollowUpResult.Unavailable
            }
            if (parent.result == null) return@withConversationLock FollowUpResult.Unfinished
            appendLocked(parent, request, order, start)
        }
    }

    // File locks coordinate processes. The mutex prevents overlapping locks in one JVM.
    suspend fun <T> withConversationLock(action: suspend () -> T): T = withContext(Dispatchers.IO) {
        appendLock.withLock {
            if (directory == null) return@withLock action()
            Files.createDirectories(directory.toPath())
            RandomAccessFile(directory.resolve("conversation.lock"), "rw").use { file ->
                file.channel.lock().use { action() }
            }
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
            save(child.copy(queueOrder = order), TaskCheckpoint())
            FollowUpResult.Started(start(child))
        }
    }

    private companion object {
        val appendLock = Mutex()
        const val DELETED_SUCCESSOR = "{\"deletedSuccessor\":true}"
        val checkpointVersion = JsonPrimitive(1)
        // Windows cannot always replace an open record. Serialize only the read and rename,
        // across all Inquiry instances, leaving encoding and temporary writes outside.
        val fileAccess = Any()
    }

    suspend fun read(id: String): TaskRecord? = readSaved(id)?.record

    suspend fun readSaved(id: String): SavedTask? {
        if (directory == null) return memory[id]
        if (!id.matches(Regex("[0-9a-f-]{36}"))) return null
        return withContext(Dispatchers.IO) {
            val file = directory.resolve("$id.json")
            try {
                val contents = synchronized(fileAccess) {
                    if (!file.isFile) return@withContext null
                    file.readText()
                }
                val data = json.decodeFromString<JsonObject>(contents)
                val record = json.decodeFromJsonElement(TaskRecord.serializer(), data)
                if (record.id != id) return@withContext null
                val version = data["checkpointVersion"]
                val payload = data["checkpoint"]
                val checkpoint = if (record.result == null && payload != null &&
                    (version == null || version == checkpointVersion)
                ) {
                    try {
                        json.decodeFromJsonElement(TaskCheckpoint.serializer(), payload).takeIf { it.matches(record) }
                    } catch (_: SerializationException) {
                        null
                    }
                } else null
                SavedTask(
                    record, checkpoint,
                    checkpointUnreadable = checkpoint == null && (version != null || payload != null),
                    implicitLegacyAppScope = version == null && record.request.allowedApps == null,
                )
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
                if (record.previousTaskId == null) {
                    deleteHistory(record.conversationId)
                    return@erase true
                }
                if (!traces.deleteForTask(id)) return@erase false
                // Preserve the occupied successor ID while erasing all Task data.
                // The same file remains the append commit point across process restarts.
                if (directory == null) {
                    deletedSuccessors.add(id)
                    memory.remove(id) != null
                } else {
                    replace(id, DELETED_SUCCESSOR)
                    true
                }
            }
        }

    private fun removeRecord(id: String) {
        if (directory == null) memory.remove(id)
        else synchronized(fileAccess) { Files.deleteIfExists(directory.resolve("$id.json").toPath()) }
    }

    suspend fun save(record: TaskRecord, checkpoint: TaskCheckpoint? = null) {
        if (directory == null) {
            memory[record.id] = SavedTask(record, checkpoint)
            return
        }
        withContext(Dispatchers.IO) {
            val data = json.encodeToJsonElement(TaskRecord.serializer(), record) as JsonObject
            // While a sensitive handoff is pending, the pending call's arguments are
            // redacted from persisted storage only; the live handler keeps its request.
            val persistedCheckpoint = checkpoint?.takeIf { it.sensitiveHandoff != null }?.let { pending ->
                pending.copy(calls = pending.calls.map { call ->
                    if (call.id == pending.sensitiveHandoff?.toolCallId) call.copy(arguments = "{}") else call
                })
            } ?: checkpoint
            val saved = if (persistedCheckpoint == null) data else JsonObject(
                data + mapOf(
                    "checkpointVersion" to checkpointVersion,
                    "checkpoint" to json.encodeToJsonElement(TaskCheckpoint.serializer(), persistedCheckpoint),
                ),
            )
            replace(record.id, saved.toString())
        }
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
