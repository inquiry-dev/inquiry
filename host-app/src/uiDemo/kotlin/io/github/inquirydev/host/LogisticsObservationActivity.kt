package io.github.inquirydev.host

import android.app.Activity
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.ScreenshotCapability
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
    private lateinit var operate: Button
    private lateinit var textOnly: Button
    private lateinit var cancelRead: Button
    private lateinit var screenshot: TextView
    private lateinit var queryScreenshot: () -> ScreenshotCapability
    private var task: TaskHandle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        inquiry = Inquiry(this, mapOf(
            "logistics" to { demoModel(supportsImages = LogisticsScreenshotDemo.installed) },
            "logistics-text" to { demoModel(supportsImages = false) },
        ))
        val target = ComponentName(LOGISTICS_FIXTURE, "$LOGISTICS_FIXTURE.LogisticsActivity")
        val trustTarget = {
            val app = applicationContext
            app.packageManager.checkSignatures(app.packageName, LOGISTICS_FIXTURE) == PackageManager.SIGNATURE_MATCH
        }
        UiOperation.install(this, inquiry, READ_LOGISTICS_SCREEN, target, Color.rgb(20, 102, 125),
            OPERATE_LOGISTICS_SCREEN, emptySet(), trustTarget)
        queryScreenshot = LogisticsScreenshotDemo.install(this, inquiry)
        val gap = (20 * resources.displayMetrics.density).toInt()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gap, gap, gap, gap)
        }
        capability = TextView(this).also(panel::addView)
        screenshot = TextView(this).also(panel::addView)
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
            setOnClickListener { readScreen(false) }
        }.also(panel::addView)
        operate = Button(this).apply {
            text = "Operate orders demo (T5)"
            setOnClickListener { operateOrders() }
        }.also(panel::addView)
        textOnly = Button(this).apply {
            text = "Read with text-only model"
            visibility = if (LogisticsScreenshotDemo.installed) View.VISIBLE else View.GONE
            setOnClickListener { readScreen(true) }
        }.also(panel::addView)
        cancelRead = Button(this).apply {
            text = "Cancel read"
            setOnClickListener { task?.let { handle -> scope.launch { inquiry.cancel(handle.id) } } }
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
        operate.isEnabled = read.isEnabled
        textOnly.isEnabled = read.isEnabled
        cancelRead.isEnabled = task != null
        screenshot.text = when (val capture = queryScreenshot()) {
            ScreenshotCapability.NotInstalled -> "Screenshots are not installed."
            is ScreenshotCapability.Unsupported -> capture.reason
            ScreenshotCapability.Initializing -> "Preparing on-device screenshot checks."
            ScreenshotCapability.Ready -> "Checked screenshots are available on request."
            is ScreenshotCapability.Unavailable -> capture.reason
        }
    }

    private fun operateOrders() {
        if (task != null || UiOperationCapability.query(this) != UiOperationCapability.Available) return
        val tools = setOf(READ_LOGISTICS_SCREEN, OPERATE_LOGISTICS_SCREEN)
        val request = TaskRequest(
            "Find the synthetic orders that are not delivered. Open the orders list, " +
                "search for the not delivered ones, and open the first one.",
            "logistics",
            integrations = tools,
            allowedApps = setOf(LOGISTICS_FIXTURE),
            targetApps = tools.associateWith { LOGISTICS_FIXTURE },
        )
        val handle = inquiry.submit(request)
        task = handle
        status.text = "Waiting for the operation to finish. Approve each action in the overlay over Logistics."
        updateCapability()
        scope.launch {
            val result = handle.awaitResult()
            status.text = when (result) {
                is TaskResult.Completed -> result.text
                TaskResult.Cancelled -> "The operation was cancelled after the current single action."
                else -> "The operation ended."
            }
            task = null
            updateCapability()
        }
    }

    private fun readScreen(textOnly: Boolean) {
        if (task != null || UiOperationCapability.query(this) != UiOperationCapability.Available) return
        val model = if (textOnly) "logistics-text" else "logistics"
        val tools = if (LogisticsScreenshotDemo.installed && !textOnly) {
            setOf(READ_LOGISTICS_SCREEN, CAPTURE_LOGISTICS_SCREEN)
        } else setOf(READ_LOGISTICS_SCREEN)
        val request = TaskRequest("Read the current synthetic logistics screen.", model,
            integrations = tools,
            allowedApps = setOf(LOGISTICS_FIXTURE),
            targetApps = tools.associateWith { LOGISTICS_FIXTURE })
        val handle = inquiry.submit(request)
        task = handle
        status.text = "Waiting for the read to finish."
        updateCapability()
        scope.launch {
            val result = handle.awaitResult()
            status.text = when (result) {
                is TaskResult.Completed -> result.text
                TaskResult.Cancelled -> "The read was cancelled."
                else -> "The read ended."
            }
            task = null
            updateCapability()
        }
    }
}

/** Scripted T5 sequence driven only by numbered tree lines from approved observations. */
private suspend fun operateDemo(request: ModelRequest, emit: suspend (ModelOutput) -> Unit) {
    fun call(actionArgs: String, id: String) = ModelOutput.Call(
        ToolCall(id, OPERATE_LOGISTICS_SCREEN, actionArgs),
    )
    fun readCall() = ModelOutput.Call(
        ToolCall("read", READ_LOGISTICS_SCREEN, """{"explanation":"I need the latest numbered Logistics screen to continue the approved operation."}"""),
    )
    fun treeOf(exchange: io.github.inquirydev.ToolExchange?): String? =
        (exchange?.result?.value as? JsonObject)?.get("tree")?.jsonPrimitive?.contentOrNull
    fun statusOf(exchange: io.github.inquirydev.ToolExchange?): String? =
        (exchange?.result?.value as? JsonObject)?.get("status")?.jsonPrimitive?.contentOrNull
    fun numberFor(tree: String, needle: String): Int? = tree.lineSequence().firstNotNullOfOrNull { line ->
        Regex("""^\s*(\d+)\s+""").find(line)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { line.contains(needle) }
    }

    val last = request.history.lastOrNull()
    val tree = treeOf(last)
    val text = when {
        last == null -> call("""{"action":"open_app","explanation":"I will open the synthetic Logistics app to find the not delivered orders."}""", "open")
        last.call.name == OPERATE_LOGISTICS_SCREEN && statusOf(last) == "acted" &&
            last.call.arguments.contains("open_app") -> readCall()
        last.call.name == READ_LOGISTICS_SCREEN && tree != null && tree.contains("Search orders") &&
            request.history.none { it.call.name == OPERATE_LOGISTICS_SCREEN && it.call.arguments.contains("\"type\"") } -> {
            val searchField = numberFor(tree, "Search orders")
            val searchButton = numberFor(tree, "Button: Search")
            if (searchField != null && searchButton != null) {
                call("""{"action":"type","number":$searchField,"submit_number":$searchButton,"text":"Not delivered","explanation":"I will search the orders for the not delivered ones and submit the search."}""", "search")
            } else ModelOutput.Text("The latest screen did not show a usable search field.")
        }
        last.call.name == OPERATE_LOGISTICS_SCREEN && statusOf(last) == "acted" &&
            last.call.arguments.contains("\"type\"") -> readCall()
        last.call.name == READ_LOGISTICS_SCREEN && tree != null && numberFor(tree, "Text: Order ") != null &&
            !tree.contains("Search orders") -> {
            val row = numberFor(tree, "Text: Order ")!!
            call("""{"action":"click","number":$row,"explanation":"I will open the first not delivered order from the latest list."}""", "open-order")
        }
        last.call.name == READ_LOGISTICS_SCREEN && tree != null && tree.contains("Search") &&
            numberFor(tree, "Text: Order ") != null && tree.contains("Not delivered") -> {
            val row = numberFor(tree, "Text: Order ")!!
            call("""{"action":"click","number":$row,"explanation":"I will open the first not delivered order from the latest list."}""", "open-order")
        }
        last.call.name == OPERATE_LOGISTICS_SCREEN && statusOf(last) == "acted" &&
            last.call.arguments.contains("\"click\"") -> readCall()
        last.call.name == READ_LOGISTICS_SCREEN && tree != null -> ModelOutput.Text(
            "Opened order detail from the latest approved screen:\n$tree\n" +
                "Inquiry stays in Logistics after the task. Return to the Host yourself to review the result; " +
                "no automatic navigation back is performed.",
        )
        else -> ModelOutput.Text("The operation could not continue from the latest approved evidence (status=${statusOf(last)}).")
    }
    emit(text)
}

private const val LOGISTICS_FIXTURE = "dev.inquiry.logistics"
private const val READ_LOGISTICS_SCREEN = "read_logistics_screen"
internal const val OPERATE_LOGISTICS_SCREEN = "operate_logistics_screen"
internal const val CAPTURE_LOGISTICS_SCREEN = "capture_logistics_screen"

internal fun demoModel(supportsImages: Boolean) = object : ToolModelClient {
    override val supportsImages = supportsImages

    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        if (request.tools.any { it.name == OPERATE_LOGISTICS_SCREEN } &&
            request.instruction.contains("not delivered", ignoreCase = true)
        ) {
            operateDemo(request, emit)
            return TokenUsage(0, 0)
        }
        if (request.history.isEmpty() && request.tools.any { it.name == READ_LOGISTICS_SCREEN }) {
            emit(ModelOutput.Call(ToolCall("read", READ_LOGISTICS_SCREEN,
                """{"explanation":"I need the visible delivery details to answer your request."}""")))
        } else {
            val exchange = request.history.lastOrNull()
            val result = exchange?.result?.value as? JsonObject
            val tree = result?.get("tree")?.jsonPrimitive?.contentOrNull
            val status = result?.get("status")?.jsonPrimitive?.contentOrNull
            if (status == "unreadable" && request.history.last().call.name == READ_LOGISTICS_SCREEN &&
                request.tools.any { it.name == CAPTURE_LOGISTICS_SCREEN }
            ) {
                emit(ModelOutput.Call(ToolCall("capture", CAPTURE_LOGISTICS_SCREEN, "{}")))
                return TokenUsage(0, 0)
            }
            val response = when {
                status == "screenshot_observed" && request.images.size == 1 ->
                    "The scripted model received a checked screenshot. It does not interpret the delivery status."
                status == "screenshot_observed" -> "The screenshot was unavailable to the model."
                tree != null -> exchange.userAnswer?.let { "${it.text}\n$tree" } ?: tree
                else -> when (status) {
                    "unreadable" -> "The delivery status could not be read from the available screen data."
                    "unexpected_screen" -> "The visible screen was outside the expected logistics demo."
                    "cancelled", "rejected" -> "The read was cancelled."
                    else -> "The reader or matching demo is unavailable."
                }
            }
            emit(ModelOutput.Text(response))
        }
        return TokenUsage(0, 0)
    }
}
