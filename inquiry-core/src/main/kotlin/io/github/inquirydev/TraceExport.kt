package io.github.inquirydev

import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.put

enum class TraceLevel(internal val wireName: String) {
    Standard("standard"), Verbose("verbose"), Full("full"),
}

private const val exportVersion = "1.0"

// This allowlist is the export contract. Adding a field to Trace, Span or Task
// records cannot add it to an export.
@OptIn(ExperimentalSerializationApi::class)
internal fun writeTraceExport(
    destination: OutputStream,
    trace: Trace,
    level: TraceLevel,
    details: List<StoredTraceDetail>,
) {
    val captures = details.filter { it.png != null }
    val document = buildJsonObject {
        put("schemaVersion", exportVersion)
        put("level", level.wireName)
        put("taskId", trace.taskId)
        put("incomplete", trace.incomplete)
        trace.finishedAtEpochMillis?.let { put("finishedAtEpochMillis", it) }
        put("spans", buildJsonArray {
            trace.spans.forEach { span ->
                add(buildJsonObject {
                    put("id", span.id)
                    span.parentId?.let { put("parentId", it) }
                    put("operation", span.operation.name)
                    put("startedAtEpochMillis", span.startedAtEpochMillis)
                    span.durationMillis?.let { put("durationMillis", it) }
                    put("status", span.status.name)
                    span.stepId?.let { put("stepId", it) }
                    span.modelClientId?.let { put("modelClientId", it) }
                    span.attempt?.let { put("attempt", it) }
                    span.error?.let { put("error", it.name) }
                    span.waitReason?.let { put("waitReason", it.name) }
                    span.toolCallId?.let { put("toolCallId", it) }
                    span.toolName?.let { put("toolName", it) }
                    span.toolOperation?.let { put("toolOperation", it.name) }
                    span.usage?.let { usage ->
                        put("usage", buildJsonObject {
                            put("inputTokens", usage.inputTokens)
                            put("outputTokens", usage.outputTokens)
                        })
                    }
                })
            }
        })
        if (level != TraceLevel.Standard) {
            put("details", buildJsonArray {
                details.forEach { detail ->
                    val value = detail.value ?: return@forEach
                    add(buildJsonObject {
                        put("kind", detail.kind.wireName)
                        put("spanId", detail.spanId)
                        put("value", value)
                    })
                }
            })
        }
        if (level == TraceLevel.Full) {
            put("screenshots", buildJsonArray {
                captures.forEachIndexed { index, capture ->
                    add(buildJsonObject {
                        put("spanId", capture.spanId)
                        put("entry", imageEntry(index))
                        put("mediaType", "image/png")
                    })
                }
            })
        }
    }
    if (level != TraceLevel.Full) {
        Json.encodeToStream(document, destination)
        return
    }
    // Close the compressor and finish the archive without taking ownership of the caller's sink.
    ZipOutputStream(object : FilterOutputStream(destination) {
        override fun close() = flush()
    }).use { zip ->
        zip.putNextEntry(ZipEntry("trace.json"))
        Json.encodeToStream(document, zip)
        zip.closeEntry()
        captures.forEachIndexed { index, capture -> zip.entry(imageEntry(index), requireNotNull(capture.png)) }
    }
}

private fun imageEntry(index: Int) = "screenshots/${index + 1}.png"

private fun ZipOutputStream.entry(name: String, bytes: ByteArray) {
    putNextEntry(ZipEntry(name))
    write(bytes)
    closeEntry()
}
