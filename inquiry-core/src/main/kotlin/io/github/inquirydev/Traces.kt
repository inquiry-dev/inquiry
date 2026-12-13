package io.github.inquirydev

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

data class TraceRetention(
    val maxAgeMillis: Long = 7L * 24 * 60 * 60 * 1000,
    val maxTasks: Int = 100,
    val enabled: Boolean = true,
) {
    init {
        require(maxAgeMillis > 0 && maxTasks > 0)
    }
}

class Traces internal constructor(private val directory: File?) {
    private val lock = Mutex()
    private val memory = mutableMapOf<String, Trace>()
    private val json = Json { ignoreUnknownKeys = true }
    private val live = ConcurrentHashMap<String, MutableStateFlow<Trace?>>()
    private val finished = linkedMapOf<String, Long>()
    private var indexed = false

    /** Shared by Inquiry instances using this store. Set before submission. */
    @Volatile var retention = TraceRetention()

    /** Deleting a live Trace also stops further collection for that Task. */
    suspend fun delete(taskId: String): Boolean = lock.withLock {
        if (read(taskId) == null) return false
        remove(taskId)
    }

    suspend fun clear() = lock.withLock {
        for (id in diskIds() + memory.keys + live.keys) remove(id)
    }

    internal suspend fun deleteForTask(id: String): Boolean = lock.withLock {
        id.matches(taskIdPattern) && remove(id)
    }

    private suspend fun remove(id: String): Boolean {
        live.remove(id)?.value = null
        memory.remove(id)
        finished.remove(id)
        if (directory == null) return true
        return withContext(Dispatchers.IO) {
            try {
                val files = listOf(
                    directory.resolve("$id.trace"),
                    directory.resolve("$id.tmp"),
                    directory.parentFile!!.resolve("$id.trace-gap"),
                )
                files.all { !it.exists() || it.delete() }
            } catch (_: Exception) {
                false
            }
        }
    }

    private suspend fun diskIds(): Set<String> {
        if (directory == null) return emptySet()
        return withContext(Dispatchers.IO) {
            try {
                val files = directory.listFiles().orEmpty().filter { it.extension == "trace" }
                val gaps = directory.parentFile!!.listFiles().orEmpty().filter { it.extension == "trace-gap" }
                (files + gaps).map { it.nameWithoutExtension }.filter { it.matches(taskIdPattern) }.toSet()
            } catch (_: Exception) {
                emptySet()
            }
        }
    }

    // Index completion times once per store. Neither a pending queue entry nor an interrupted
    // Task has a completion time. Copying or restoring the files does not reset their age.
    private suspend fun rotate() {
        if (!indexed) {
            for (id in diskIds()) read(id)?.finishedAtEpochMillis?.let { finished[id] = it }
            indexed = true
        }
        val policy = retention
        val cutoff = System.currentTimeMillis() - policy.maxAgeMillis
        val ordered = finished.entries.sortedBy { it.value }
        for ((index, entry) in ordered.withIndex()) {
            if (index >= ordered.size - policy.maxTasks && entry.value > cutoff) break
            remove(entry.key)
        }
    }

    internal fun begin(trace: Trace) {
        live[trace.taskId] = MutableStateFlow(trace.snapshot())
    }

    internal fun recording(id: String) = live.containsKey(id)

    /** Emit the latest complete snapshot and follow changes until completion or deletion. */
    fun observe(taskId: String): Flow<Trace> = flow {
        val active = live[taskId]
        if (active == null) {
            get(taskId)?.let { emit(it) }
        } else {
            emitAll(active.transformWhile { trace ->
                if (trace != null) emit(trace)
                trace?.running == true
            })
        }
    }.onCompletion { cause ->
        // first(), take() and cancelled screens aren't failed receivers.
        if (cause != null && cause !is CancellationException) withContext(NonCancellable) {
            lock.withLock {
                val trace = read(taskId) ?: return@withLock
                val marked = write(trace.copy(incomplete = true))
                live[taskId]?.value = marked
            }
        }
    }

    suspend fun get(taskId: String): Trace? = lock.withLock {
        rotate()
        read(taskId)
    }

    private suspend fun read(taskId: String): Trace? {
        live[taskId]?.let { return it.value }
        memory[taskId]?.let { return it }
        if (directory == null) return null
        if (!taskId.matches(taskIdPattern)) return null
        return withContext(Dispatchers.IO) {
            try {
                val file = directory.resolve("$taskId.trace")
                val gap = directory.parentFile!!.resolve("$taskId.trace-gap")
                when {
                    gap.isFile -> json.decodeFromString<Trace>(gap.readText())
                    file.isFile -> json.decodeFromString<Trace>(file.readText())
                    else -> null
                }?.also { require(it.taskId == taskId) }?.interrupted()?.snapshot()
            } catch (_: Exception) {
                Trace(taskId, emptyList(), incomplete = true)
            }
        }
    }

    internal suspend fun cancelSaved(taskId: String) = lock.withLock {
        val trace = read(taskId) ?: return@withLock
        complete(trace.copy(spans = trace.spans.map {
            if (it.parentId == null) it.copy(status = SpanStatus.Cancelled, error = null) else it
        }))
    }

    internal suspend fun resume(id: String, reopen: (Trace) -> Trace) = lock.withLock {
        if (!retention.enabled) return@withLock
        val trace = read(id)?.takeIf { it.spans.isNotEmpty() } ?: return@withLock
        finished.remove(id)
        begin(reopen(trace))
    }

    internal suspend fun save(trace: Trace, parked: Boolean = false) = lock.withLock {
        val active = live[trace.taskId] ?: return@withLock
        val next = trace.copy(incomplete = trace.incomplete || active.value?.incomplete == true)
        if (next.running) {
            active.value = write(next)
        } else {
            active.value = if (parked) write(next) else complete(next)
            live.remove(trace.taskId)
        }
    }

    private suspend fun complete(trace: Trace): Trace {
        val now = System.currentTimeMillis()
        val saved = write(trace.copy(finishedAtEpochMillis = now))
        finished[trace.taskId] = now
        rotate()
        return saved
    }

    private suspend fun write(value: Trace): Trace {
        val trace = value.snapshot()
        if (directory == null) {
            memory[trace.taskId] = trace
            return trace
        }
        return withContext(Dispatchers.IO) {
            val gap = directory.parentFile!!.resolve("${trace.taskId}.trace-gap")
            try {
                directory.mkdirs()
                val target = directory.resolve("${trace.taskId}.trace")
                val pending = directory.resolve("${trace.taskId}.tmp")
                try {
                    pending.writeText(json.encodeToString(trace))
                    Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE)
                } finally {
                    pending.delete()
                }
                gap.delete()
                memory.remove(trace.taskId)
                trace
            } catch (_: Exception) {
                // The diagnostics directory itself may be unavailable. Keep a best-effort
                // gap marker separate from both the Trace and the mandatory Task record.
                val partial = trace.copy(incomplete = true)
                memory[trace.taskId] = partial
                runCatching { gap.writeText(json.encodeToString(partial.copy(spans = emptyList()))) }
                partial
            }
        }
    }
}

private val taskIdPattern = Regex("[0-9a-f-]{36}")
private val Trace.running get() = spans.firstOrNull()?.status == SpanStatus.Running

private fun Trace.snapshot() = copy(spans = Collections.unmodifiableList(spans))

private fun Trace.interrupted(): Trace = if (!running) this else copy(
    incomplete = true,
    spans = spans.map {
        if (it.status == SpanStatus.Running) it.copy(status = SpanStatus.Interrupted, error = SpanError.Interrupted)
        else it
    },
)
