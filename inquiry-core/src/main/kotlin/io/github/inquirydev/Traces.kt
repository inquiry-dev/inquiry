package io.github.inquirydev

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import kotlinx.serialization.json.JsonElement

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
    private data class DetailConfig(
        val level: TraceLevel,
        val review: TraceDetailReview?,
        val retention: TraceDetailRetention,
    )

    private val lock = Mutex()
    private val memory = mutableMapOf<String, Trace>()
    private val json = Json { ignoreUnknownKeys = true }
    private val live = ConcurrentHashMap<String, MutableStateFlow<Trace?>>()
    private val finished = linkedMapOf<String, Long>()
    private var indexed = false
    private val details = directory?.parentFile?.resolve("trace-details")?.let(::TraceDetailStore)
    @Volatile private var detailConfig: DetailConfig? = null

    /** Shared by Inquiry instances using this store. Set before submission. */
    @Volatile var retention = TraceRetention()

    // Screens read Traces from Android Main, which may be busy or blocked. Recording shares
    // this lock, so the holder must never need the caller's thread to release it.
    private suspend fun <T> locked(action: suspend () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { action() } }

    /** Configure collection for this Task store. Detailed collection starts after opt-in. */
    suspend fun configureDetails(
        context: Context,
        level: TraceLevel,
        review: TraceDetailReview? = null,
        retention: TraceDetailRetention = TraceDetailRetention(),
    ) = locked {
        if (level == TraceLevel.Standard) {
            detailConfig = null
            return@locked
        }
        check(BuildConfig.DEBUG) { "Detailed Trace diagnostics require a debug Inquiry build" }
        val app = context.applicationContext
        check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            "Detailed Trace diagnostics require a debuggable Host App"
        }
        withContext(Dispatchers.IO) {
            val root = directory?.parentFile?.canonicalFile
            check(root != null && listOf(app.filesDir, app.noBackupFilesDir).any {
                root.toPath().startsWith(it.canonicalFile.toPath())
            }) { "Detailed Trace diagnostics require an app-private Task record directory" }
            requireNotNull(details).rotate(retention)
        }
        detailConfig = DetailConfig(level, review, retention)
    }

    /** Deleting a live Trace also stops further collection for that Task. */
    suspend fun delete(taskId: String): Boolean = locked {
        if (!taskId.matches(taskIdPattern)) return@locked false
        if (read(taskId) == null && taskId !in detailIds()) return@locked false
        remove(taskId)
    }

    suspend fun clear() = locked {
        for (id in diskIds() + detailIds() + memory.keys + live.keys) remove(id)
    }

    internal suspend fun deleteForTask(id: String): Boolean = locked {
        id.matches(taskIdPattern) && remove(id)
    }

    private suspend fun remove(id: String, includeDetails: Boolean = true): Boolean {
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
                val removed = files.map { !it.exists() || it.delete() }.all { it }
                if (includeDetails) details?.remove(id)
                removed
            } catch (_: Exception) {
                false
            }
        }
    }

    private suspend fun detailIds(): Set<String> = withContext(Dispatchers.IO) {
        try {
            details?.taskIds().orEmpty()
        } catch (_: IOException) {
            emptySet()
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
            remove(entry.key, includeDetails = false)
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
            locked { markIncomplete(taskId) }
        }
    }

    suspend fun get(taskId: String): Trace? = locked {
        rotate()
        if (!rotateDetails()) markIncomplete(taskId)
        read(taskId)
    }

    /** Write one JSON document or a Full ZIP. The caller retains ownership of destination. */
    suspend fun export(
        taskId: String,
        destination: OutputStream,
        level: TraceLevel = TraceLevel.Standard,
    ): Boolean {
        val (trace, records) = locked export@{
            val config = detailConfig
            if (level != TraceLevel.Standard) {
                check(BuildConfig.DEBUG && config != null && config.level >= level) {
                    "Requested Trace export level is disabled"
                }
            }
            rotate()
            if (!rotateDetails()) markIncomplete(taskId)
            if (read(taskId) == null) return@export null
            val saved = if (level == TraceLevel.Standard) emptyList() else withContext(Dispatchers.IO) {
                try {
                    requireNotNull(details).read(taskId, level)
                } catch (_: Exception) {
                    emptyList<StoredTraceDetail>().also { markIncomplete(taskId) }
                }
            }
            requireNotNull(read(taskId)) to saved
        } ?: return false
        try {
            withContext(Dispatchers.IO) { writeTraceExport(destination, trace, level, records) }
        } catch (failure: IOException) {
            locked { markIncomplete(taskId) }
            throw failure
        }
        return true
    }

    private suspend fun rotateDetails(): Boolean =
        try {
            withContext(Dispatchers.IO) {
                details?.rotate(detailConfig?.retention ?: TraceDetailRetention())
            }
            true
        } catch (_: IOException) {
            false
        }

    private suspend fun markIncomplete(taskId: String) {
        val trace = read(taskId) ?: return
        val marked = write(trace.copy(incomplete = true))
        live[taskId]?.value = marked
    }

    internal suspend fun reviewDetail(taskId: String, spanId: Int, kind: TraceDetailKind, candidate: JsonElement) {
        val config = detailConfig ?: return
        val review = config.review ?: return
        if (!recording(taskId)) return
        val value = try {
            review.project(kind, candidate) ?: return
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            locked { if (recording(taskId)) markIncomplete(taskId) }
            return
        }
        locked {
            if (detailConfig !== config || !recording(taskId)) return@locked
            try {
                writeDetail(taskId, StoredTraceDetail(spanId, kind, value), config.retention)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                markIncomplete(taskId)
            }
        }
    }

    // The screen producer must complete its Sensitive Screen check before providing
    // a tree, and all screenshot safety checks before supplying a Bitmap. There is
    // deliberately no raw OCR input or public API for attaching arbitrary captures.
    @JvmSynthetic
    internal suspend fun recordScreen(
        taskId: String,
        spanId: Int,
        tree: JsonElement?,
        screenshot: Bitmap?,
        screenCheck: ScreenDiagnosticCheck,
        screenshotCheck: ScreenDiagnosticCheck,
    ) {
        if (screenCheck != ScreenDiagnosticCheck.Passed || screenshotCheck == ScreenDiagnosticCheck.Sensitive) return
        tree?.let { reviewDetail(taskId, spanId, TraceDetailKind.ScreenTree, it) }
        if (screenshot == null || screenshotCheck != ScreenDiagnosticCheck.Passed) return
        locked {
            val config = detailConfig ?: return@locked
            if (config.level != TraceLevel.Full || !recording(taskId)) return@locked
            try {
                withContext(Dispatchers.IO) {
                    if (screenshot.width.toLong() * screenshot.height > 2_000_000) {
                        throw IOException("Trace screenshot exceeds size limit")
                    }
                    val png = ByteArrayOutputStream()
                    if (!screenshot.compress(Bitmap.CompressFormat.PNG, 100, png)) {
                        throw IOException("Could not encode Trace screenshot")
                    }
                    requireNotNull(details).write(
                        taskId, StoredTraceDetail(spanId, TraceDetailKind.ScreenTree, png = png.toByteArray()),
                        config.retention,
                    )
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                markIncomplete(taskId)
            }
        }
    }

    private suspend fun writeDetail(taskId: String, detail: StoredTraceDetail, retention: TraceDetailRetention) {
        withContext(Dispatchers.IO) { requireNotNull(details).write(taskId, detail, retention) }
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

    internal suspend fun finishSaved(taskId: String, result: TaskResult) = locked {
        val trace = read(taskId) ?: return@locked
        // Recovery can fail before execution reopens the root. Child outcomes remain interrupted.
        complete(trace.copy(spans = trace.spans.map {
            if (it.parentId == null) it.copy(status = result.spanStatus, error = result.spanError) else it
        }))
    }

    internal suspend fun resume(id: String, reopen: (Trace) -> Trace) = locked {
        if (!retention.enabled) return@locked
        val trace = read(id)?.takeIf { it.spans.isNotEmpty() } ?: return@locked
        finished.remove(id)
        begin(reopen(trace))
    }

    internal suspend fun save(trace: Trace, parked: Boolean = false) = locked {
        val active = live[trace.taskId] ?: return@locked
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
        val detailsRotated = rotateDetails()
        val saved = write(trace.copy(finishedAtEpochMillis = now, incomplete = trace.incomplete || !detailsRotated))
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

internal enum class ScreenDiagnosticCheck { Passed, Sensitive, Incomplete }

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
