package io.github.inquirydev.host

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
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
import io.github.inquirydev.ToolExchange
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.ToolResult
import io.github.inquirydev.UiOperationCapability
import io.github.inquirydev.ui.UiOperation
import java.io.IOException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal class LogisticsDemo {
    private lateinit var inquiry: Inquiry
    lateinit var queryScreenshot: () -> ScreenshotCapability
        private set

    fun models() = mapOf(
        "logistics" to { demoModel(LogisticsScreenshotDemo.installed, inquiry::restoreOrderProgress) },
        "logistics-text" to { demoModel(supportsImages = false) },
    )

    fun install(host: HostApplication) {
        inquiry = host.inquiry
        val target = ComponentName(LOGISTICS_FIXTURE, "$LOGISTICS_FIXTURE.LogisticsActivity")
        UiOperation.install(host, host.inquiry, READ_LOGISTICS_SCREEN, target, Color.rgb(20, 102, 125),
            OPERATE_LOGISTICS_SCREEN, emptySet()) {
            host.packageManager.checkSignatures(host.packageName, LOGISTICS_FIXTURE) == PackageManager.SIGNATURE_MATCH
        }
        queryScreenshot = LogisticsScreenshotDemo.install(host, host.inquiry)
    }
}

private const val FIND_ORDERS = "Find the synthetic orders that are not delivered. Open the orders list, " +
    "search for the not delivered ones, and return the full list to the Host app."

class LogisticsObservationActivity : Activity() {
    private val scope = MainScope()
    private val host get() = application as HostApplication
    private val inquiry get() = host.inquiry
    private lateinit var capability: TextView
    private lateinit var status: TextView
    private lateinit var settings: Button
    private lateinit var read: Button
    private lateinit var operate: Button
    private lateinit var textOnly: Button
    private lateinit var cancelRead: Button
    private lateinit var screenshot: TextView
    private var taskId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            setOnClickListener { taskId?.let { id -> scope.launch { inquiry.cancel(id) } } }
        }.also(panel::addView)
        panel.addView(Button(this).apply {
            text = "Task Inspector"
            setOnClickListener {
                startActivity(Intent(this@LogisticsObservationActivity, TaskInspectorActivity::class.java)
                    .putExtra(INSPECTOR_TASK_ID, taskId))
            }
        })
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
        savedInstanceState?.getString("taskId")?.let { id ->
            taskId = id
            scope.launch {
                val handle = inquiry.get(id)
                if (handle != null && !handle.state.value.isInterrupted) {
                    watch(handle)
                } else {
                    status.text = "Open Task Inspector to review Task $id."
                    taskId = null
                    updateCapability()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("taskId", taskId)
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
        read.isEnabled = state == UiOperationCapability.Available && taskId == null
        operate.isEnabled = read.isEnabled
        textOnly.isEnabled = read.isEnabled
        cancelRead.isEnabled = taskId != null
        screenshot.text = when (val capture = host.logistics.queryScreenshot()) {
            ScreenshotCapability.NotInstalled -> "Screenshots are not installed."
            is ScreenshotCapability.Unsupported -> capture.reason
            ScreenshotCapability.Initializing -> "Preparing on-device screenshot checks."
            ScreenshotCapability.Ready -> "Checked screenshots are available on request."
            is ScreenshotCapability.Unavailable -> capture.reason
        }
    }

    private fun operateOrders() {
        if (taskId != null || UiOperationCapability.query(this) != UiOperationCapability.Available) return
        val tools = setOf(READ_LOGISTICS_SCREEN, OPERATE_LOGISTICS_SCREEN)
        val request = TaskRequest(
            FIND_ORDERS,
            "logistics",
            integrations = tools,
            allowedApps = setOf(LOGISTICS_FIXTURE),
            targetApps = tools.associateWith { LOGISTICS_FIXTURE },
        )
        watch(inquiry.submit(request))
    }

    private fun readScreen(textOnly: Boolean) {
        if (taskId != null || UiOperationCapability.query(this) != UiOperationCapability.Available) return
        val model = if (textOnly) "logistics-text" else "logistics"
        val tools = if (LogisticsScreenshotDemo.installed && !textOnly) {
            setOf(READ_LOGISTICS_SCREEN, CAPTURE_LOGISTICS_SCREEN)
        } else setOf(READ_LOGISTICS_SCREEN)
        val request = TaskRequest("Read the current synthetic logistics screen.", model,
            integrations = tools,
            allowedApps = setOf(LOGISTICS_FIXTURE),
            targetApps = tools.associateWith { LOGISTICS_FIXTURE })
        watch(inquiry.submit(request))
    }

    private fun watch(handle: TaskHandle) {
        taskId = handle.id
        val operation = handle.instruction == FIND_ORDERS
        val message = if (operation) "Waiting for the operation to finish. Approve each action in the overlay over Logistics."
            else "Waiting for the read to finish."
        status.text = "$message\nTask ID: ${handle.id}"
        updateCapability()
        scope.launch {
            val result = handle.awaitResult()
            status.text = when (result) {
                is TaskResult.Completed -> result.text
                TaskResult.Cancelled -> if (operation) "The operation was cancelled."
                    else "The read was cancelled."
                else -> if (operation) "The operation ended." else "The read ended."
            }
            taskId = null
            updateCapability()
        }
    }
}

private data class OrdersEvidence(val complete: Boolean, val undelivered: List<String>)

// One model instance per Task. Remember only list conclusions for omitted exchanges.
// Foreground, action success and navigation targets always come from the latest screen.
private class OrderProgress {
    val lists = mutableMapOf<String, OrdersEvidence>()
    var successfulSearch: String? = null
    /** The order shown by each exchange whose tree was an order detail. */
    val details = mutableMapOf<String, String>()

    fun remember(exchange: ToolExchange) {
        val status = statusOf(exchange)
        if (status != "acted" && status != "observed") return
        val id = exchange.call.id
        if (actionOf(exchange) == "type" && status == "acted") successfulSearch = id
        val tree = treeOf(exchange) ?: return
        val labels = entriesOf(tree).map { it.second }
        // A detail repeats one order's heading and status; it is never list evidence.
        val detail = detailOrder(tree)
        if (detail != null) details[id] = detail
        else if (labels.any { it.startsWith("Order ") || it == "Orders" || it == "Search orders" }) {
            lists[id] = ordersEvidence(tree)
        }
    }

    fun field(exchange: ToolExchange?, key: String): String? =
        (exchange?.result?.value as? JsonObject)?.get(key)?.jsonPrimitive?.contentOrNull
    fun treeOf(exchange: ToolExchange?): String? = field(exchange, "tree")
    fun statusOf(exchange: ToolExchange?): String? = field(exchange, "status")
    fun actionOf(exchange: ToolExchange?): String? =
        exchange?.takeIf { it.call.name == OPERATE_LOGISTICS_SCREEN }
            ?.let { Regex(""""action"\s*:\s*"([a-z_]+)"""").find(it.call.arguments)?.groupValues?.get(1) }

    fun detailOrder(tree: String): String? {
        if (entriesOf(tree).any { it.second == "Orders" || it.second == "Search orders" }) return null
        return Regex("""(?m)^\s*1\s+Heading:\s+Order ([A-Za-z0-9]+)\s*\[""").find(tree)?.groupValues?.get(1)
    }

    fun entriesOf(tree: String): List<Pair<Int, String>> = tree.lineSequence().mapNotNull { line ->
        val match = Regex("""^\s*(\d+)\s+[^:]+:\s+(.*?)\s*\[[^\]]*\]\s*$""").matchEntire(line) ?: return@mapNotNull null
        val number = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
        number to match.groupValues[2].trim()
    }.toList()

    fun ordersEvidence(tree: String): OrdersEvidence {
        val entries = entriesOf(tree)
        val undelivered = mutableListOf<String>()
        var complete = entries.isNotEmpty()
        // Numbered rows must be a contiguous, duplicate-free sequence and every
        // numbered line must parse; a malformed or missing later row makes the
        // whole list evidence incomplete rather than silently shorter.
        val numbers = entries.map { it.first }
        if (numbers.distinct().size != numbers.size) complete = false
        if (numbers.zipWithNext().any { (a, b) -> b != a + 1 }) complete = false
        val parsedNumbers = numbers.toSet()
        for (line in tree.lineSequence()) {
            val numbered = Regex("""^\s*(\d+)\s+.*$""").matchEntire(line) ?: continue
            if (numbered.groupValues[1].toIntOrNull() !in parsedNumbers) complete = false
        }
        val seenIds = mutableSetOf<String>()
        for ((index, entry) in entries.withIndex()) {
            val isStatus = entry.second == "Delivered" || entry.second == "Not delivered"
            if (isStatus) {
                val prev = entries.getOrNull(index - 1)?.second
                if (prev == null || !prev.startsWith("Order ")) complete = false
                continue
            }
            if (!entry.second.startsWith("Order ")) continue
            val id = Regex("""Order ([A-Za-z0-9]+)""").matchEntire(entry.second)?.groupValues?.get(1)
            if (id == null) { complete = false; continue }
            if (!seenIds.add(id)) complete = false
            when (entries.getOrNull(index + 1)?.second) {
                "Not delivered" -> undelivered += id
                "Delivered" -> Unit
                else -> complete = false
            }
        }
        if (entries.none { it.second.startsWith("Order ") }) complete = false
        return OrdersEvidence(complete, if (complete) undelivered else emptyList())
    }
}

// ModelRequest has no Task ID. Only one Task can be running in the Host. Exclude
// parked and queued copies even when their deterministic call IDs are identical.
private suspend fun Inquiry.restoreOrderProgress(request: ModelRequest): OrderProgress {
    val progress = OrderProgress()
    if (request.history.none { it.result.format == ToolResult.Format.ScreenOmitted }) return progress
    val running = unfinished().singleOrNull { record ->
        if (record.isQueued || record.request.modelClientId != "logistics" ||
            record.request.instruction != request.instruction) return@singleOrNull false
        val state = get(record.id)?.state?.value ?: return@singleOrNull false
        !state.isInterrupted && !state.isQueued && state.result == null
    } ?: return progress
    val saved = running.steps.flatMap { it.exchanges }
    if (saved.map { it.call } != request.history.map { it.call }) return progress
    for ((index, exchange) in saved.withIndex()) {
        if (request.history[index].result.format != ToolResult.Format.ScreenOmitted) continue
        if (exchange.call.name != READ_LOGISTICS_SCREEN && exchange.call.name != OPERATE_LOGISTICS_SCREEN) continue
        if (exchange.result.screen && exchange.result.format == ToolResult.Format.Full) progress.remember(exchange)
    }
    return progress
}

/**
 * Scripted T5 sequence driven only by numbered lines of approved tree evidence.
 * The undelivered list is parsed from order/status pairs in those trees, never
 * assumed. Sign-in and verification screens are handed to the User by the SDK;
 * this model never enters credentials or acts on a sensitive screen.
 */
private suspend fun OrderProgress.operateDemo(request: ModelRequest, emit: suspend (ModelOutput) -> Unit) {
    val hostPackages = setOf(
        "io.github.inquirydev.host",
        "io.github.inquirydev.host.automation",
        "io.github.inquirydev.host.full",
    )
    val history = request.history
    val usedIds = history.map { it.call.id }.toSet()
    fun nextId(tool: String): String {
        var n = history.count { it.call.name == tool } + 1
        var id = "t5-$tool-$n"
        while (id in usedIds) { n++; id = "t5-$tool-$n" }
        return id
    }
    fun act(args: String) = ModelOutput.Call(ToolCall(nextId(OPERATE_LOGISTICS_SCREEN), OPERATE_LOGISTICS_SCREEN, args))
    fun readCall() = ModelOutput.Call(
        ToolCall(nextId(READ_LOGISTICS_SCREEN), READ_LOGISTICS_SCREEN,
            """{"explanation":"I need a fresh numbered Logistics screen from the latest approved observation to continue."}"""),
    )

    fun isSensitiveLabel(label: String): Boolean =
        label == "Sign in" || label == "Verify your sign-in" || label == "Demo account" ||
            label == "Verification complete" || label.contains("Verification code")

    fun boolField(exchange: ToolExchange?, key: String): Boolean? =
        (exchange?.result?.value as? JsonObject)?.get(key)?.jsonPrimitive?.contentOrNull
            ?.toBooleanStrictOrNull()

    // A Back only counts as successful on positive metadata: acted status with
    // accepted and executed both explicitly true. Missing or contradictory
    // metadata is unknown, never success.
    fun successfulActed(exchange: ToolExchange?): Boolean =
        statusOf(exchange) == "acted" && boolField(exchange, "accepted") == true &&
            boolField(exchange, "executed") == true

    // Positive fresh evidence for one more Back: the tree returned by the
    // successful first Back itself shows the safe, in-scope Logistics home
    // screen (same fixture package in foreground and header, Browse orders
    // present, no sensitive or orders content, well-formed numbered rows).
    fun isSafeLogisticsHome(tree: String?, foreground: String?): Boolean {
        if (foreground != LOGISTICS_FIXTURE || tree == null) return false
        val header = tree.lineSequence().firstOrNull { it.isNotBlank() } ?: return false
        if (!header.contains("($LOGISTICS_FIXTURE)")) return false
        val entries = entriesOf(tree)
        if (entries.isEmpty()) return false
        val numbers = entries.map { it.first }
        if (numbers.distinct().size != numbers.size) return false
        if (numbers.zipWithNext().any { (a, b) -> b != a + 1 }) return false
        val parsedNumbers = numbers.toSet()
        for (line in tree.lineSequence()) {
            val numbered = Regex("""^\s*(\d+)\s+.*$""").matchEntire(line) ?: continue
            if (numbered.groupValues[1].toIntOrNull() !in parsedNumbers) return false
        }
        val labels = entries.map { it.second }
        if (labels.any(::isSensitiveLabel)) return false
        if ("Browse orders" !in labels) return false
        if (labels.any { it.startsWith("Order ") || it == "Orders" || it == "Search orders" }) return false
        return true
    }

    // Collect list evidence in order. A tree returned by (or after) a search type
    // action is the filtered list; earlier orders trees are the mixed list.
    var mixed: OrdersEvidence? = null
    var filtered: OrdersEvidence? = null
    var mixedIncomplete = false
    var filteredIncomplete = false
    var seenType = false
    // A Back issued on an order detail returns to the list; it is not part of the way out.
    var onDetail = false
    val detailBacks = mutableSetOf<String>()
    for (exchange in history) {
        if (actionOf(exchange) == "type") seenType = true
        if (exchange.result.format != ToolResult.Format.ScreenOmitted) remember(exchange)
        if (actionOf(exchange) == "back") {
            if (onDetail) detailBacks += exchange.call.id
            if (statusOf(exchange) == "acted") onDetail = false
        }
        if (exchange.call.id in details) onDetail = true
        else if (exchange.call.id in lists) onDetail = false
        val evidence = lists[exchange.call.id] ?: continue
        // A later incomplete/malformed orders tree blocks any list claim until
        // a complete tree supersedes it; it never falls back to an earlier list.
        if (seenType) {
            if (evidence.complete) { filtered = evidence; filteredIncomplete = false }
            else filteredIncomplete = true
        } else {
            if (evidence.complete) { mixed = evidence; mixedIncomplete = false }
            else mixedIncomplete = true
        }
    }
    val searched = history.any { it.call.id == successfulSearch }
    val inconsistent = mixed != null && filtered != null &&
        mixed.undelivered.toSet() != filtered.undelivered.toSet()
    val undelivered: List<String>? = when {
        inconsistent -> null
        filteredIncomplete -> null
        mixedIncomplete -> if (filtered != null && searched) filtered.undelivered else null
        mixed != null -> mixed.undelivered
        filtered != null && searched -> filtered.undelivered
        else -> null
    }
    // Backs on the way out. A read directly after one means it was refused as stale and never ran.
    // The status of an older exchange is omitted; its call is not.
    val wayOut = history.indices.filter { actionOf(history[it]) == "back" && history[it].call.id !in detailBacks }
    val returnBacks = wayOut.count { history.getOrNull(it + 1)?.call?.name != READ_LOGISTICS_SCREEN }
    val last = history.lastOrNull()
    val lastStatus = statusOf(last)
    val lastAction = actionOf(last)
    val lastForeground = field(last, "foreground")
    val detailBack = last != null && last.call.id in detailBacks

    fun listText(): String = if (undelivered == null) {
        "No undelivered list is reported from incomplete or conflicting approved Logistics evidence."
    } else {
        "Undelivered orders from the approved Logistics list evidence: " +
            undelivered.joinToString(", ").ifEmpty { "(none)" }
    }

    fun returnFallback(reason: String): ModelOutput.Text = ModelOutput.Text(
        "${listText()}\n$reason A confirmed return to the Host app could not be confirmed from the latest " +
            "evidence${lastForeground?.let { " (foreground: $it)" } ?: ""}. " +
            "Return to the Inquiry Logistics Reader yourself to review this result.",
    )

    fun backCall() = act("""{"action":"back","consequential":false,"explanation":"I will go back from Logistics toward the Host app now that the undelivered list is complete."}""")

    val output: ModelOutput = when {
        last == null -> act("""{"action":"open_app","consequential":false,"explanation":"I will open the synthetic Logistics app to find the not delivered orders."}""")

        // Return phase: a further Back is issued only on positive fresh evidence
        // (successful first Back whose own tree is the safe Logistics home
        // screen). Every other latest state -- uncertain or missing foreground
        // or metadata, waiting_for_user, declined/failed transitions, sensitive
        // or non-home trees -- stops with the manual fallback and no action.
        // Back from the detail goes on only from the list it returned to, or from a
        // result that says nothing yet and can be read again.
        detailBack && lastStatus != "stale_number" && !(lastStatus == "acted" &&
            (treeOf(last)?.let { tree -> entriesOf(tree).any { it.second == "Search orders" } }
                ?: (lastForeground == LOGISTICS_FIXTURE || field(last, "handoff") == "completed"))) ->
            returnFallback(
                when (lastStatus) {
                    "rejected" -> "Back to the orders list was declined by the User (rejected), so no further Back was issued."
                    "cancelled" -> "Back to the orders list was cancelled, so no further Back was issued."
                    else -> "Back from the order detail did not show the orders list, so no further Back was issued."
                },
            )

        lastAction == "back" && !detailBack && lastStatus != "stale_number" -> when {
            undelivered != null && !inconsistent && successfulActed(last) &&
                lastForeground in hostPackages -> ModelOutput.Text(
                "${listText()}\nReturned to the Host app: the latest action reported foreground " +
                    "$lastForeground (foreground evidence: $lastForeground).",
            )
            undelivered != null && !inconsistent && returnBacks == 1 && successfulActed(last) &&
                isSafeLogisticsHome(treeOf(last), lastForeground) -> backCall()
            // The SDK reports a Back that landed on the Home app with no tree and no foreground.
            undelivered != null && !inconsistent && successfulActed(last) && treeOf(last) == null &&
                lastForeground == "unknown" && field(last, "handoff") == null -> ModelOutput.Text(
                "${listText()}\nThe list is complete. Inquiry could not confirm the return to the Host app. " +
                    "Open the Inquiry Logistics Reader yourself.",
            )
            else -> returnFallback(
                when (lastStatus) {
                    "rejected" -> "The return action was declined by the User (rejected), so no further Back was issued."
                    "cancelled" -> "The return action was cancelled, so no further Back was issued."
                    "waiting_for_user" -> "The return action is waiting for the User personally, so no further Back was issued. " +
                        "I will not automate or read a sign-in, verification, or other sensitive screen."
                    null -> "The latest Back evidence is missing status metadata, so no further Back was issued."
                    else -> "No further Back was issued because the latest evidence (status=$lastStatus) does not positively " +
                        "show a successful first Back landing on the safe Logistics home screen."
                },
            )
        }

        lastStatus == "stale_number" -> readCall()

        lastStatus == "rejected" -> ModelOutput.Text(
            "The operation stopped because the User declined the action (rejected). " +
                "No undelivered list is reported, because the latest approved evidence is incomplete.",
        )
        lastStatus == "cancelled" -> ModelOutput.Text(
            "The operation stopped because it was cancelled. " +
                "No undelivered list is reported from incomplete evidence.",
        )
        lastStatus == "unreadable" -> ModelOutput.Text(
            "The operation stopped because the current Logistics screen could not be read (unreadable). " +
                "I will not guess its contents or report an undelivered list from it.",
        )
        lastStatus == "unexpected_screen" -> ModelOutput.Text(
            "The operation stopped because the visible screen was unexpected (unexpected_screen), " +
                "outside the expected Logistics demo. No order detail or list is reported from it.",
        )
        // A launched-only open_app whose handoff already completed reports the launch
        // honestly (status=launched, executed=false, no tree): resume once via a fresh
        // read, which re-checks sensitivity, Grant and takes its own one-read approval.
        // Continue alone released no tree, and the app is never launched a second time.
        (lastStatus == "launched" || lastStatus == "waiting_for_user") &&
            field(last, "handoff") == "completed" &&
            boolField(last, "launched") == true -> readCall()
        lastStatus == "waiting_for_user" -> ModelOutput.Text(
            "The operation is paused at a screen that needs the User personally. " +
                "I will not automate or read a sign-in, verification, or other sensitive screen. " +
                "Complete that step yourself, return to the Host app reader, and tap Continue so the SDK " +
                "performs a fresh check before anything continues.",
        )
        lastStatus != null && lastStatus !in setOf("acted", "observed") -> ModelOutput.Text(
            "The operation could not continue from the latest approved evidence (status=$lastStatus). " +
                "No undelivered list is reported from incomplete evidence.",
        )
        lastStatus == null -> ModelOutput.Text(
            "The operation could not continue because the latest evidence is missing its status metadata. " +
                "No undelivered list is reported from incomplete evidence, and no further action was taken.",
        )

        else -> {
            val tree = treeOf(last)
            if (tree == null) {
                // An executed action (for example Browse orders landing on the
                // sensitive sign-in screen) returns no tree. Re-read so the SDK
                // can hand a sensitive screen to the User and resume safely.
                readCall()
            } else {
                val entries = entriesOf(tree)
                val labels = entries.map { it.second }
                val sensitive = labels.any(::isSensitiveLabel)
                val browse = entries.firstOrNull { it.second == "Browse orders" }
                val searchField = entries.firstOrNull { it.second == "Search orders" }
                val searchButton = entries.firstOrNull { it.second == "Search" }
                val isOrders = "Orders" in labels || searchField != null
                val currentEvidence = ordersEvidence(tree)
                val currentUndelivered = when {
                    inconsistent || filteredIncomplete -> null
                    mixedIncomplete -> if (filtered != null && searched) filtered.undelivered else null
                    mixed != null -> mixed.undelivered
                    searched && currentEvidence.complete -> currentEvidence.undelivered
                    !searched && currentEvidence.complete -> currentEvidence.undelivered
                    else -> null
                }
                when {
                    sensitive -> ModelOutput.Text(
                        "The latest screen is a sign-in or verification screen that needs the User personally. " +
                            "I will not automate or read it. Complete sign in yourself in Logistics, then return " +
                            "to the Host app reader and tap Continue so the SDK performs a fresh check.",
                    )
                    inconsistent -> ModelOutput.Text(
                        "The mixed and searched Logistics lists disagree, so the undelivered list is not " +
                            "reported from inconsistent evidence.",
                    )
                    // A refused Back was read again: only the return rules apply from here. A read
                    // reports its app, not a foreground.
                    wayOut.isNotEmpty() -> if (undelivered != null && (
                            returnBacks == 0 && isOrders ||
                                returnBacks <= 1 && isSafeLogisticsHome(tree, field(last, "foreground") ?: field(last, "app"))
                            )
                    ) backCall() else returnFallback(
                        "The screen read after a refused Back does not show where another Back would lead, " +
                            "so no further Back was issued.",
                    )
                    detailOrder(tree) != null -> if (detailOrder(tree) == undelivered?.firstOrNull()) {
                        act("""{"action":"back","consequential":false,"explanation":"I have read the order detail and will go back to the orders list."}""")
                    } else {
                        ModelOutput.Text(
                            "The open order detail is not the first undelivered order in the approved list, " +
                                "so the operation stops here without guessing an outcome.",
                        )
                    }
                    isOrders && !searched && searchField != null && searchButton != null -> act(
                        """{"action":"type","consequential":false,"number":${searchField.first},"submit_number":${searchButton.first},"text":"Not delivered","explanation":"I will search the orders for the not delivered ones and submit the search as one combined approved action."}""",
                    )
                    isOrders && currentUndelivered != null -> {
                        val first = currentUndelivered.firstOrNull()
                        val row = entries.firstOrNull { it.second == "Order $first" }
                        when {
                            details.isNotEmpty() || first == null -> backCall()
                            row != null -> act(
                                """{"action":"click","consequential":false,"number":${row.first},"explanation":"I will open order $first, the first one not delivered."}""",
                            )
                            else -> ModelOutput.Text(
                                "The first undelivered order is not on the latest approved list, so the " +
                                    "operation stops here without guessing an outcome.",
                            )
                        }
                    }
                    isOrders -> ModelOutput.Text(
                        "The latest orders list is incomplete (an order row has no following status), so no " +
                            "undelivered list is guessed from it.",
                    )
                    browse != null -> act(
                        """{"action":"click","consequential":false,"number":${browse.first},"explanation":"I will open Orders from the Logistics home screen."}""",
                    )
                    else -> ModelOutput.Text(
                        "The latest approved Logistics screen is neither the home screen with Browse orders " +
                            "nor the orders list, so the operation stops here without guessing an outcome.",
                    )
                }
            }
        }
    }
    emit(output)
}

private const val LOGISTICS_FIXTURE = "dev.inquiry.logistics"
internal const val READ_LOGISTICS_SCREEN = "read_logistics_screen"
internal const val OPERATE_LOGISTICS_SCREEN = "operate_logistics_screen"
internal const val CAPTURE_LOGISTICS_SCREEN = "capture_logistics_screen"

internal fun demoModel(supportsImages: Boolean) = demoModel(supportsImages) { OrderProgress() }

private fun demoModel(
    supportsImages: Boolean,
    restore: suspend (ModelRequest) -> OrderProgress,
) = object : ToolModelClient {
    override val supportsImages = supportsImages
    private var progress: OrderProgress? = null

    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        val exchange = request.history.lastOrNull()
        val result = exchange?.result?.value as? JsonObject
        val status = result?.get("status")?.jsonPrimitive?.contentOrNull
        // A restarted read or unexecuted action returns only a safety check. Request
        // a new, separately approved read without replaying the redacted call.
        if (status == "handoff_completed" && result["handoff"]?.jsonPrimitive?.contentOrNull == "completed" &&
            result["target"]?.jsonPrimitive?.contentOrNull == LOGISTICS_FIXTURE &&
            request.tools.any { it.name == READ_LOGISTICS_SCREEN }
        ) {
            emit(ModelOutput.Call(ToolCall("fresh-read-${request.history.size}", READ_LOGISTICS_SCREEN,
                """{"explanation":"I need a new approved read of Logistics after your handoff."}""")))
            return TokenUsage(0, 0)
        }
        if (request.tools.any { it.name == OPERATE_LOGISTICS_SCREEN } &&
            request.instruction.contains("not delivered", ignoreCase = true)
        ) {
            val orders = progress ?: restore(request).also { progress = it }
            orders.operateDemo(request, emit)
            return TokenUsage(0, 0)
        }
        if (request.history.isEmpty() && request.tools.any { it.name == READ_LOGISTICS_SCREEN }) {
            emit(ModelOutput.Call(ToolCall("read", READ_LOGISTICS_SCREEN,
                """{"explanation":"I need the visible delivery details to answer your request."}""")))
        } else {
            val tree = result?.get("tree")?.jsonPrimitive?.contentOrNull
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
