package io.github.inquirydev

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Only Task data crosses this boundary. Factories, UI objects and exceptions stay in memory. */
internal class TaskRecords(private val directory: File?) {
    class WriteFailure(cause: IOException) : IOException(cause)

    private val memory = ConcurrentHashMap<String, TaskRecord>()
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

    suspend fun read(id: String): TaskRecord? {
        if (directory == null) return memory[id]
        if (!id.matches(Regex("[0-9a-f-]{36}"))) return null
        return withContext(Dispatchers.IO) {
            val file = directory.resolve("$id.json")
            try {
                if (!file.isFile) return@withContext null
                // Windows can reject atomic replacement while a progress reader has the file open.
                val text = synchronized(this@TaskRecords) { file.readText() }
                json.decodeFromString<TaskRecord>(text).takeIf { it.id == id }
            } catch (_: IOException) {
                null
            } catch (_: SerializationException) {
                null
            }
        }
    }

    suspend fun save(record: TaskRecord) {
        if (directory == null) {
            memory[record.id] = record
            return
        }
        withContext(Dispatchers.IO) {
            directory.mkdirs()
            val target = directory.resolve("${record.id}.json")
            val pending = directory.resolve("${record.id}.tmp")
            try {
                pending.writeText(json.encodeToString(record))
                synchronized(this@TaskRecords) { Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE) }
            } catch (error: IOException) {
                throw WriteFailure(error)
            } finally {
                pending.delete()
            }
        }
    }
}
