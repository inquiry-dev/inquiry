package io.github.inquirydev.host

import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.nativebridge.NativeHostTools
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal object PdfDemo {
    const val enabled = true
    fun models(app: HostApplication) = mapOf(WEEKLY_PDF_MODEL to {
        check(app.pdfReady) { "Could not register the weekly PDF tool" }
        model()
    })

    fun install(app: HostApplication): Boolean {
        val adapter = NativeHostTools(app.inquiry.tools)
        System.loadLibrary("inquiry_weekly_pdf")
        return register(adapter, app.cacheDir.absolutePath)
    }

    private external fun register(adapter: NativeHostTools, cacheDirectory: String): Boolean

    private fun model() = ToolModelClient { request, emit ->
        val previous = request.conversation.lastOrNull()
        val summary = previous?.takeIf { it.instruction.equals(SUMMARIZE_MEETINGS, ignoreCase = true) }
            ?.steps?.joinToString("") { it.text }.orEmpty()
        when {
            request.history.isNotEmpty() -> {
                val result = request.history.single().result
                val error = result.error
                val fileId = (result.value as? JsonObject)?.get("id") as? JsonPrimitive
                val message = when {
                    result.interrupted -> "PDF creation was interrupted. Its outcome is unknown."
                    error != null -> error
                    fileId?.isString == true -> "Weekly meeting PDF created."
                    else -> "Could not create the weekly PDF."
                }
                emit(ModelOutput.Text(message))
            }
            summary.isBlank() -> emit(ModelOutput.Text("Summarize this week's meetings before creating a PDF."))
            else -> {
                // The scripted demo leaves time to switch away from the Host App.
                delay(1_500)
                val arguments = JsonObject(mapOf("summary" to JsonPrimitive(summary)))
                emit(ModelOutput.Call(ToolCall("weekly-pdf", "weekly_pdf", arguments.toString())))
            }
        }
        TokenUsage(0, 0)
    }
}
