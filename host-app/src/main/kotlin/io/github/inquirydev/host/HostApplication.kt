package io.github.inquirydev.host

import android.app.Application
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelClient
import io.github.inquirydev.TokenUsage
import kotlinx.coroutines.delay

internal const val SCRIPTED = "scripted"

class HostApplication : Application() {
    lateinit var inquiry: Inquiry
        private set

    override fun onCreate() {
        super.onCreate()
        inquiry = Inquiry(mapOf(SCRIPTED to ::ScriptedModelClient), noBackupFilesDir.resolve("tasks"))
    }
}

private class ScriptedModelClient : ModelClient {
    override suspend fun generate(instruction: String, emitText: suspend (String) -> Unit): TokenUsage {
        val prefix = "Offline reply: "
        emitText(prefix)
        delay(600)
        emitText(instruction)

        // The demo model treats each whitespace-delimited word as a token.
        fun tokens(text: String) = Regex("\\S+").findAll(text).count().toLong()
        return TokenUsage(tokens(instruction), tokens(prefix + instruction))
    }
}
