package io.github.inquirydev.host

import io.github.inquirydev.FileRef
import io.github.inquirydev.ModelClient
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val SHARE_DEMO_MODEL = "scripted-share-sample"

internal object ShareDemo {
    val enabled get() = !PdfDemo.enabled
    private const val asset = "inquiry-sample.pdf"
    private const val register = "register_sample_pdf"

    fun models(): Map<String, () -> ModelClient> =
        if (enabled) mapOf(SHARE_DEMO_MODEL to ::model) else emptyMap()

    fun reset(app: HostApplication) {
        if (enabled && app.filesDir.resolve(asset).exists()) restoreSample(app)
    }

    private fun restoreSample(app: HostApplication) {
        val staging = Files.createTempFile(app.filesDir.toPath(), "sample-", ".pdf")
        try {
            app.assets.open(asset).use { input ->
                Files.newOutputStream(staging).use { input.copyTo(it) }
            }
            Files.move(staging, app.filesDir.resolve(asset).toPath(), ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(staging)
        }
    }

    fun install(app: HostApplication) {
        if (!enabled) return
        app.inquiry.tools.register(register, "Register the sample PDF in this Conversation.", """{"type":"object"}""") {
            val original = withContext(Dispatchers.IO) {
                app.filesDir.resolve(asset).also { file ->
                    if (!file.exists()) restoreSample(app)
                }
            }
            Json.encodeToJsonElement(FileRef.serializer(),
                app.inquiry.tools.files().register(original, "application/pdf"))
        }
    }

    private fun model() = ToolModelClient { request, emit ->
        when (request.history.size) {
            0 -> emit(ModelOutput.Call(ToolCall("register", register, "{}")))
            1 -> {
                val ref = request.history.single().result.value?.let { Json.decodeFromJsonElement<FileRef>(it) }
                if (ref == null) emit(ModelOutput.Text("The sample PDF could not be registered."))
                else emit(ModelOutput.Call(ToolCall("share", "share_file", Json.encodeToString(mapOf("fileId" to ref.id)))))
            }
            else -> {
                val status = request.history.last().result.value?.jsonObject?.get("status")?.jsonPrimitive?.content
                emit(ModelOutput.Text(when (status) {
                    "unconfirmed" -> "Opened the receiving app with a read-only copy. Check that app to confirm the outcome."
                    "cancelled" -> "The app switch was cancelled."
                    "rejected" -> "The file handoff was declined."
                    else -> "The sample PDF could not be handed off."
                }))
            }
        }
        TokenUsage(0, 0)
    }
}
