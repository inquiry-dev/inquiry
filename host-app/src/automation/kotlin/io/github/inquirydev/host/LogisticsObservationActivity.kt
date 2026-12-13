package io.github.inquirydev.host

import android.app.Activity
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.UiOperationCapability
import io.github.inquirydev.ui.UiOperation
import java.io.IOException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

class LogisticsObservationActivity : Activity() {
    private val scope = MainScope()
    private lateinit var inquiry: Inquiry
    private lateinit var capability: TextView
    private lateinit var status: TextView
    private lateinit var settings: Button
    private lateinit var read: Button
    private var task: TaskHandle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        inquiry = Inquiry(this, mapOf("logistics" to ::demoModel))
        UiOperation.install(this, inquiry, READ_LOGISTICS_SCREEN,
            ComponentName(LOGISTICS_FIXTURE, "$LOGISTICS_FIXTURE.LogisticsActivity")) {
            val app = applicationContext
            app.packageManager.checkSignatures(app.packageName, LOGISTICS_FIXTURE) == PackageManager.SIGNATURE_MATCH
        }
        val gap = (20 * resources.displayMetrics.density).toInt()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gap, gap, gap, gap)
        }
        capability = TextView(this).also(panel::addView)
        settings = Button(this).apply {
            text = "Open accessibility settings"
            setOnClickListener {
                if (!UiOperation.openSettings(this@LogisticsObservationActivity)) {
                    status.text = "Accessibility settings are unavailable."
                }
            }
        }.also(panel::addView)
        read = Button(this).apply {
            text = "Read logistics screen"
            setOnClickListener { readScreen() }
        }.also(panel::addView)
        panel.addView(Button(this).apply {
            text = "Forget logistics grant"
            setOnClickListener {
                scope.launch {
                    try {
                        inquiry.authorizations.list().filter { it.targetPackage == LOGISTICS_FIXTURE }
                            .forEach { inquiry.authorizations.revoke(it.id) }
                        status.text = "The logistics grant has been cleared."
                    } catch (_: IOException) {
                        status.text = "The logistics grant could not be updated."
                    }
                }
            }
        })
        status = TextView(this).also(panel::addView)
        setContentView(ScrollView(this).apply { addView(panel) })
    }

    override fun onResume() {
        super.onResume()
        inquiry.tools.hostUi.attach(this)
        updateCapability()
    }

    override fun onPause() {
        inquiry.tools.hostUi.detach(this)
        super.onPause()
    }

    override fun onDestroy() {
        // The demo Task is local to this screen. Cancel its consent and any in-flight read.
        task?.let { handle -> MainScope().launch { inquiry.cancel(handle.id) } }
        scope.cancel()
        super.onDestroy()
    }

    private fun updateCapability() {
        val state = UiOperationCapability.query(this)
        capability.text = when (state) {
            UiOperationCapability.NotInstalled -> "The optional reader is absent."
            UiOperationCapability.Unsupported -> "The reader requires Android 11 and a non-Play build."
            UiOperationCapability.Disabled -> "Enable Inquiry Screen Reader to read the synthetic demo."
            UiOperationCapability.Available -> "The reader is enabled. Install the matching Inquiry Logistics demo."
        }
        settings.isEnabled = state == UiOperationCapability.Disabled
        read.isEnabled = state == UiOperationCapability.Available && task == null
    }

    private fun readScreen() {
        if (task != null || UiOperationCapability.query(this) != UiOperationCapability.Available) return
        val request = TaskRequest("Read the current synthetic logistics screen.", "logistics",
            integrations = setOf(READ_LOGISTICS_SCREEN),
            allowedApps = setOf(LOGISTICS_FIXTURE),
            targetApps = mapOf(READ_LOGISTICS_SCREEN to LOGISTICS_FIXTURE))
        val handle = inquiry.submit(request)
        task = handle
        status.text = "Waiting for the read to finish."
        updateCapability()
        scope.launch {
            val result = handle.awaitResult()
            status.text = (result as? TaskResult.Completed)?.text ?: "The read ended."
            task = null
            updateCapability()
        }
    }
}

private const val LOGISTICS_FIXTURE = "dev.inquiry.logistics"
private const val READ_LOGISTICS_SCREEN = "read_logistics_screen"

private fun demoModel() = object : ToolModelClient {
    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        if (request.history.isEmpty() && request.tools.any { it.name == READ_LOGISTICS_SCREEN }) {
            emit(ModelOutput.Call(ToolCall("read", READ_LOGISTICS_SCREEN,
                """{"explanation":"I need the visible delivery details to answer your request."}""")))
        } else {
            val exchange = request.history.lastOrNull()
            val result = exchange?.result?.value as? JsonObject
            val tree = result?.get("tree")?.jsonPrimitive?.contentOrNull
            val status = result?.get("status")?.jsonPrimitive?.contentOrNull
            val screen = exchange?.userAnswer?.text
            val observed = tree?.let { if (screen == null) it else "$screen\n$it" }
            emit(ModelOutput.Text(observed ?: when (status) {
                "unreadable" -> "This screen has no readable delivery status or visible detail."
                "unexpected_screen" -> "The visible screen was outside the expected logistics demo."
                "cancelled", "rejected" -> "The read was cancelled."
                else -> "The reader or matching demo is unavailable."
            }))
        }
        return TokenUsage(0, 0)
    }
}
