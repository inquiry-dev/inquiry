package io.github.inquirydev

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

enum class TraceDetailKind(internal val wireName: String) {
    ModelInput("modelInput"),
    ModelOutput("modelOutput"),
    ToolArguments("toolArguments"),
    ToolResult("toolResult"),
    ScreenTree("screenTree"),
}

/**
 * Return a projection that is safe to retain, or null to withhold the value.
 * Use an allowlist appropriate to the Host App's data. The Harness never falls back
 * to storing the candidate. The reviewer runs inline and must return promptly.
 */
fun interface TraceDetailReview {
    fun project(kind: TraceDetailKind, candidate: JsonElement): JsonElement?
}

data class TraceDetailRetention(
    val maxAgeMillis: Long = 24L * 60 * 60 * 1000,
    val maxBytes: Long = 100_000_000,
) {
    init {
        require(maxAgeMillis > 0 && maxBytes > 0)
    }
}

internal data class StoredTraceDetail(
    val spanId: Int,
    val kind: TraceDetailKind,
    val value: JsonElement? = null,
    val png: ByteArray? = null,
)

@Serializable
private data class DetailRecord(
    val spanId: Int,
    val kind: String,
    val value: JsonElement? = null,
    val png: String? = null,
    val schemaMajor: Int,
)

// Owned by Traces. Directory operations run on IO under the same lock as Trace deletion.
internal class TraceDetailStore(private val directory: File) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun files(): List<File> {
        if (!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) return emptyList()
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) throw IOException("Invalid Trace details directory")
        return (directory.listFiles() ?: throw IOException("Cannot list Trace details"))
            .filter { filePattern.matches(it.name) && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
    }

    fun taskIds(): Set<String> = files().map { it.name.substringBefore('_') }.toSet()

    fun remove(taskId: String) {
        files().filter { it.name.startsWith("${taskId}_") }.forEach { Files.deleteIfExists(it.toPath()) }
    }

    fun rotate(retention: TraceDetailRetention, reservedBytes: Long = 0) {
        val cutoff = System.currentTimeMillis() - retention.maxAgeMillis
        var remaining = retention.maxBytes - reservedBytes
        for (file in files().sortedByDescending { it.name.substringAfter('_') }) {
            val created = file.name.substringAfter('_').substringBefore('_').toLong()
            val size = Files.size(file.toPath())
            if (created <= cutoff || size > remaining) {
                Files.deleteIfExists(file.toPath())
                // Once the size limit is reached, expire older entries as well.
                if (created > cutoff) remaining = 0
            } else {
                remaining -= size
            }
        }
    }

    fun write(taskId: String, detail: StoredTraceDetail, retention: TraceDetailRetention) {
        val record = DetailRecord(
            detail.spanId, detail.kind.wireName, detail.value,
            detail.png?.let { Base64.getEncoder().encodeToString(it) }, schemaMajor = 1,
        )
        val bytes = json.encodeToString(record).toByteArray(Charsets.UTF_8)
        if (bytes.size > retention.maxBytes || bytes.size > maxRecordBytes) {
            throw IOException("Trace detail exceeds size limit")
        }
        rotate(retention, bytes.size.toLong())
        Files.createDirectories(directory.toPath())
        val millis = System.currentTimeMillis().toString().padStart(13, '0')
        val order = sequence.incrementAndGet().toString().padStart(19, '0')
        val suffix = if (detail.png == null) "json" else "image"
        val name = "${taskId}_${millis}_${order}_${UUID.randomUUID()}.$suffix"
        // A process interrupted during a write leaves at most an age/size-accounted pending file.
        val pending = directory.resolve("$name.pending").toPath()
        try {
            Files.write(pending, bytes)
            Files.move(pending, directory.resolve(name).toPath(), ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    fun read(taskId: String, level: TraceLevel): List<StoredTraceDetail> = files()
        .filter { it.name.startsWith("${taskId}_") && (it.extension == "json" ||
            (level == TraceLevel.Full && it.extension == "image")) }
        .sortedBy { it.name }
        .mapNotNull { file ->
            if (Files.size(file.toPath()) > maxRecordBytes) throw IOException("Oversized Trace detail")
            val record = json.decodeFromString<DetailRecord>(file.readText())
            if (record.schemaMajor != 1) throw IOException("Unsupported Trace detail format")
            val kind = TraceDetailKind.entries.firstOrNull { it.wireName == record.kind } ?: return@mapNotNull null
            if (file.extension == "image") {
                if (kind != TraceDetailKind.ScreenTree || record.png == null) throw IOException("Invalid screenshot record")
                StoredTraceDetail(record.spanId, kind, png = Base64.getDecoder().decode(record.png))
            } else {
                StoredTraceDetail(record.spanId, kind, value = record.value)
            }
        }

    private companion object {
        val sequence = AtomicLong()
        val filePattern = Regex("[0-9a-f-]{36}_[0-9]{13}_[0-9]{19}_[0-9a-f-]{36}\\.(json|image)(\\.pending)?")
        const val maxRecordBytes = 12 * 1024 * 1024
    }
}
