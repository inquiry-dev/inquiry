package io.github.inquirydev.host

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TaskState
import io.github.inquirydev.Trace
import io.github.inquirydev.TraceLevel
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.UiOperationCapability
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

internal const val INSPECTOR_TASK_ID = "io.github.inquirydev.host.inspector.TASK_ID"

class TaskInspectorActivity : Activity() {
    private val screen = MainScope()
    private val host get() = application as HostApplication
    private val inquiry get() = host.inquiry
    private var refresh: Job? = null
    private var observing: Job? = null
    private var observingTrace: Job? = null
    private var task: TaskHandle? = null
    private var trace: Trace? = null
    private var traceLoaded = false
    private val liveCalls = InspectorCalls()
    private var selected: String? = null
    private var recent: String? = null
    private var section = Section.Tasks
    private var callFilter: CallKey? = null
    private var exportId: String? = null
    private var busy = false
    private lateinit var content: LinearLayout
    private lateinit var details: LinearLayout
    private lateinit var feedback: TextView
    private lateinit var scroll: ScrollView
    private var lastRows: List<TaskRow>? = null
    private var lastState: TaskState? = null
    private var lastTrace: Trace? = null
    private var lastCalls: List<CallRow>? = null
    private var elapsedLabel: TextView? = null

    private enum class Section { Tasks, Record, Trace, Access }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = ink
        window.navigationBarColor = ink
        recent = savedInstanceState?.getString("recent") ?: intent.getStringExtra(INSPECTOR_TASK_ID)
        selected = savedInstanceState?.getString("selected")
        section = savedInstanceState?.getString("section")?.let(Section::valueOf) ?: Section.Tasks
        callFilter = savedInstanceState?.getString("callKey")?.let {
            CallKey(savedInstanceState.getInt("callStep"), it)
        }
        exportId = savedInstanceState?.getString("exportId")
        showPage()
    }

    override fun onResume() {
        super.onResume()
        refreshPage()
    }

    override fun onPause() {
        refresh?.cancel()
        observing?.cancel()
        observingTrace?.cancel()
        observing = null
        super.onPause()
    }

    override fun onDestroy() {
        screen.cancel()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("recent", recent)
        outState.putString("selected", selected)
        outState.putString("section", section.name)
        outState.putString("callKey", callFilter?.id)
        callFilter?.let { outState.putInt("callStep", it.step) }
        outState.putString("exportId", exportId)
    }

    @Deprecated("Android Activity back callback")
    override fun onBackPressed() {
        when {
            section == Section.Tasks -> finish()
            section == Section.Trace && callFilter != null -> navigate(Section.Record)
            else -> navigate(Section.Tasks)
        }
    }

    private fun navigate(next: Section, id: String? = selected, filter: CallKey? = null) {
        if (selected != id) {
            task = null
            trace = null
            traceLoaded = false
            liveCalls.clear()
        }
        selected = id
        section = next
        callFilter = filter
        showPage()
        refreshPage()
    }

    private fun showPage() {
        val root = column().apply {
            fitsSystemWindows = true
            isFocusableInTouchMode = true
            setBackgroundColor(paper)
        }
        val header = root.columnWithPadding(20, 12).apply { setBackgroundColor(ink) }
        header.label("Task Inspector", 26f, Color.WHITE, true)
        header.label("Inquiry demo Host", 14f, Color.rgb(171, 208, 213))
        val tabs = LinearLayout(this)
        header.addView(tabs)
        tabs.tab("Tasks", section != Section.Access, dark = true) { navigate(Section.Tasks) }
        tabs.tab("Capabilities & approvals", section == Section.Access, dark = true) { navigate(Section.Access) }
        feedback = root.label("", 14f, accent, true).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(20), dp(6), dp(20), dp(6))
        }
        scroll = ScrollView(this).apply { isFillViewport = true }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        content = column().apply { setPadding(dp(20), dp(14), dp(20), dp(24)) }
        scroll.addView(content)
        setContentView(root)
        root.requestFocus()
        lastRows = null
        lastState = null
        lastTrace = null
        lastCalls = null
        elapsedLabel = null
        when (section) {
            Section.Tasks -> {
                content.heading("Tasks")
                details = content.columnWithPadding(0, 0)
                details.label("Loading Tasks…", 15f, muted)
                content.heading("Find a Task by ID")
                val input = EditText(this).apply {
                    hint = "Task ID"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    isSingleLine = true
                    setTextColor(ink)
                    setHintTextColor(muted)
                }
                content.addView(input)
                content.action("Open Task") {
                    val id = input.text.toString().trim()
                    if (id.isEmpty()) input.error = "Enter a Task ID"
                    else {
                        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                            .hideSoftInputFromWindow(input.windowToken, 0)
                        navigate(Section.Record, id)
                    }
                }
            }
            Section.Record, Section.Trace -> {
                val detailTabs = LinearLayout(this)
                content.addView(detailTabs)
                detailTabs.tab("Task record", section == Section.Record) { navigate(Section.Record) }
                detailTabs.tab("Trace timeline", section == Section.Trace) {
                    navigate(Section.Trace)
                }
                details = content.columnWithPadding(0, 0)
                details.label("Loading Task…", 15f, muted)
            }
            Section.Access -> {
                content.heading("Available capabilities")
                content.card {
                    label(if (PdfDemo.enabled) "Native demo" else "Core demo", 17f, ink, true)
                    label("Scripted offline models, Host Tools, user questions and approvals, Task recovery and Trace diagnostics.")
                    label("Model clients  ·  " + host.modelClientIds.joinToString(), 14f, muted)
                    val installedDemoTools = demoTools + listOfNotNull("register_sample_pdf".takeIf { ShareDemo.enabled })
                    label("Demo tools  ·  " + installedDemoTools.joinToString(), 14f, muted)
                    label("App handoff  ·  " + (listOf("find_apps_for_action") + handoffTools).joinToString(), 14f, muted)
                    label("Document picker  ·  " + pickerTools.joinToString(), 14f, muted)
                    if (PdfDemo.enabled) label("Native Host Tool  ·  weekly_pdf", 14f, muted)
                    val reader = when (UiOperationCapability.query(this@TaskInspectorActivity)) {
                        UiOperationCapability.NotInstalled -> null
                        UiOperationCapability.Unsupported -> "Unavailable on this device"
                        UiOperationCapability.Disabled -> "Disabled"
                        UiOperationCapability.Available -> "Enabled"
                    }
                    if (reader != null) label("Inquiry Logistics Reader  ·  $reader", 14f, muted)
                    val screenshot = when (val capability = ScreenshotCapability.query(this@TaskInspectorActivity)) {
                        ScreenshotCapability.NotInstalled -> null
                        is ScreenshotCapability.Unsupported -> capability.reason
                        ScreenshotCapability.Initializing -> "Preparing on-device checks."
                        ScreenshotCapability.Ready -> "Available on request."
                        is ScreenshotCapability.Unavailable -> capability.reason
                    }
                    if (screenshot != null) label("Checked screenshots  ·  $screenshot", 14f, muted)
                }
                content.heading("Saved authorizations")
                details = content.columnWithPadding(0, 0)
                details.label("Loading authorizations…", 15f, muted)
            }
        }
    }

    private fun refreshPage() {
        refresh?.cancel()
        observing?.cancel()
        observingTrace?.cancel()
        observing = null
        observingTrace = null
        refresh = screen.launch {
            try {
                when (section) {
                    Section.Tasks -> while (isActive) {
                        loadTasks()
                        delay(750)
                    }
                    Section.Access -> loadAuthorizations()
                    Section.Record, Section.Trace -> watchTask(requireNotNull(selected))
                }
            } catch (_: IOException) {
                notice("Could not read the latest data.")
            }
        }
    }

    private suspend fun loadTasks() {
        val records = inquiry.unfinished()
        val latest = recent?.takeIf { id -> records.none { it.id == id } }?.let { inquiry.record(it) }
        val rows = (records + listOfNotNull(latest)).mapNotNull { record ->
            val state = inquiry.get(record.id)?.state?.value ?: return@mapNotNull null
            TaskRow(record.id, record.request.instruction, state.summary(null).title)
        }
        if (lastRows == rows) return
        lastRows = rows
        details.removeAllViews()
        if (rows.isEmpty()) details.label("No running, queued or saved Tasks.", 15f, muted)
        rows.forEach { row ->
            details.card {
                label(row.status, 14f, accent, true)
                label(row.instruction, 17f, ink, true).maxLines = 2
                action("Inspect Task") { navigate(Section.Record, row.id) }
            }
        }
    }

    private suspend fun watchTask(id: String) {
        while (coroutineContext.isActive) {
            // Saved handles are read-only snapshots. Reopen them to see an explicit resume elsewhere.
            val current = if (task?.state?.value?.isInterrupted == false) task else inquiry.get(id)
            trace = inquiry.traces.get(id)
            traceLoaded = true
            if (current != null && current !== task) {
                task = current
                recent = id
                attach(current)
            } else if (current != null && observing == null) {
                attach(current)
            }
            renderTask()
            if (current == null) return
            if (current.state.value.result == null && observingTrace?.isActive != true) {
                observingTrace = screen.launch {
                    inquiry.traces.observe(id).collect {
                        trace = it
                        renderTask()
                    }
                }
            }
            delay(650)
        }
    }

    private fun attach(handle: TaskHandle) {
        observing?.cancel()
        observing = screen.launch {
            handle.observe().collect { event ->
                if (event is TaskEvent.Tool) liveCalls.accept(event)
                renderTask()
            }
        }
    }

    private fun renderTask() {
        if (section != Section.Record && section != Section.Trace) return
        val state = task?.state?.value
        val currentTrace = trace
        if (state == null) {
            details.removeAllViews()
            details.label("Task record unavailable. Check the Task ID.", 15f, muted)
            return
        }
        val resumable = state.result == null && (state.isInterrupted || state.pauseReason != null)
        val elapsed = currentTrace.elapsed(state.result == null && !resumable)
        val calls = liveCalls.rows(state, currentTrace, requireNotNull(selected))
        elapsedLabel?.text = "Elapsed  $elapsed"
        if (lastState == state && lastTrace == currentTrace && lastCalls == calls) return
        lastState = state
        lastTrace = currentTrace
        lastCalls = calls
        details.removeAllViews()
        elapsedLabel = null
        val summary = state.summary(currentTrace)
        details.card {
            label(summary.title, 20f, accent, true)
            label(summary.reason, 15f)
            val next = when {
                resumable -> "Resume Task"
                summary.openHost -> "Continue in Host"
                else -> null
            }
            if (next != null) action(next) {
                if (resumable) confirmResume(requireNotNull(selected))
                else openHost(requireNotNull(selected))
            }.isEnabled = !busy
            if (state.result == null) action("Cancel Task", outlined = true) {
                confirmCancel(requireNotNull(selected))
            }.isEnabled = !busy
        }
        if (section == Section.Record) showRecord(state, calls, elapsed)
        else showTrace(currentTrace, elapsed)
    }

    private fun showRecord(state: TaskState, calls: List<CallRow>, elapsed: String) {
        details.card {
            label("Task record", 17f, ink, true)
            label(task?.instruction.orEmpty(), 16f)
            identifier("Task  ${selected.orEmpty()}")
            task?.conversationId?.takeIf { it != selected }?.let { identifier("Conversation  $it") }
            val usage = (state.result as? TaskResult.Completed)?.usage ?: trace?.reportedUsage()
            elapsedLabel = label("Elapsed  $elapsed", 14f, muted)
            label(usage?.display() ?: "Token counts unavailable", 14f, muted)
        }
        details.heading("Model output")
        details.card {
            label(state.text.ifBlank { "No text reported yet." }, 16f).setTextIsSelectable(true)
        }
        details.heading("Tool calls & results")
        if (calls.isEmpty()) details.label("No tool calls recorded.", 15f, muted)
        calls.forEach { call ->
            details.card {
                label(call.name, 17f, ink, true)
                label(call.outcome, 15f)
                identifier("Step ${call.key.step}  ·  Call ${call.key.id}")
                if (call.events.isNotEmpty()) label(call.events.joinToString(" → "), 14f, muted)
                if (trace?.spans?.any { it.matches(call.key) } == true) {
                    action("Trace this call", outlined = true) { navigate(Section.Trace, filter = call.key) }
                }
            }
        }
    }

    private fun showTrace(value: Trace?, elapsed: String) {
        details.heading("Trace timeline")
        val filter = callFilter
        if (filter != null) {
            details.identifier("Step ${filter.step}  ·  Call ${filter.id}")
            details.action("Show all spans", outlined = true) { navigate(Section.Trace) }
        }
        if (value == null) {
            details.label(if (traceLoaded) "Trace unavailable. The Task record is still readable." else "Loading Trace…")
            return
        }
        if (value.incomplete) details.label("Trace incomplete. Use the Task record for recorded results.", 15f, accent, true)
        elapsedLabel = details.label("Elapsed  $elapsed", 14f, muted)
        value.reportedUsage()?.let { details.label(it.display(), 14f, muted) }
        val spans = if (filter == null) value.spans else value.spans.filter { it.matches(filter) }
        if (spans.isEmpty()) details.label("No spans available for this view.", 15f, muted)
        spans.forEach { span ->
            details.card {
                label(span.title(), 17f, ink, true)
                val offset = span.startedAtEpochMillis - value.spans.first().startedAtEpochMillis
                label("+${offset.coerceAtLeast(0)} ms  ·  ${span.statusLine()}", 15f)
                identifier(span.identifiers())
                span.usage?.let { label(it.display(), 14f, muted) }
            }
        }
        if (filter == null) details.action("Export Standard Trace", outlined = true) {
            try {
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(Intent.EXTRA_TITLE, "inquiry-trace-${value.taskId}.json")
                }, EXPORT_TRACE)
                exportId = value.taskId
            } catch (_: ActivityNotFoundException) {
                notice("This device has no document picker.")
            }
        }
    }

    @Deprecated("Android Activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != EXPORT_TRACE) return
        val id = exportId
        exportId = null
        val uri = data?.data
        if (resultCode != RESULT_OK || id == null || uri == null) return
        screen.launch {
            try {
                val written = contentResolver.openOutputStream(uri)?.use {
                    inquiry.traces.export(id, it, TraceLevel.Standard)
                }
                notice(if (written == true) "Standard Trace saved." else "Trace no longer available.")
            } catch (_: IOException) {
                notice("Could not save the Trace.")
            } catch (_: SecurityException) {
                notice("Could not write to the selected document.")
            }
        }
    }

    private suspend fun loadAuthorizations() {
        val grants = inquiry.authorizations.list()
        details.removeAllViews()
        if (grants.none { it.targetPackage == null }) details.label("No remembered approvals.", 15f, muted)
        if (grants.none { it.targetPackage != null }) details.label("No remembered Target App Grants.", 15f, muted)
        grants.forEach { grant ->
            val target = grant.targetPackage
            val kind = if (target == null) "approval" else "Target App Grant"
            details.card {
                label(target ?: grant.toolName, 17f, ink, true)
                if (target != null) label("Target App Grant · ${grant.toolName}")
                label(if (grant.taskId == null) "Always allowed" else "Allowed for this Task")
                grant.taskId?.let { identifier("Task  $it") }
                action("Revoke $kind", outlined = true) {
                    AlertDialog.Builder(this@TaskInspectorActivity)
                        .setTitle("Revoke $kind for ${target ?: grant.toolName}?")
                        .setMessage("Future calls may ask for approval again.")
                        .setNegativeButton("Keep", null)
                        .setPositiveButton("Revoke") { _, _ ->
                            change {
                                val revoked = inquiry.authorizations.revoke(grant.id)
                                loadAuthorizations()
                                val subject = if (target == null) "Approval" else "Target App Grant"
                                notice(if (revoked) "$subject revoked." else "$subject already removed.")
                            }
                        }.show()
                }
            }
        }
    }

    private fun confirmResume(id: String) {
        AlertDialog.Builder(this)
            .setTitle("Resume this Task?")
            .setMessage("Inquiry will check its current tools and approvals and continue from saved progress.")
            .setNegativeButton("Keep paused", null)
            .setPositiveButton("Resume") { _, _ ->
                change {
                    val review = host.review.value as? Review.Paused
                    if (review?.id == id) {
                        resumeReview(review)
                        return@change
                    }
                    val resumed = inquiry.resume(id)
                    replaceHandle(id, resumed)
                    host.refreshRecoveryNotice()
                    if (resumed == null) notice("This Task is no longer awaiting resume.")
                }
            }.show()
    }

    private fun resumeReview(review: Review.Paused) {
        val notifications = getSystemService(NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled() ||
            notifications.getNotificationChannel(REVIEW_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
        ) {
            notice("Enable Note reviews in Inquiry’s notification settings to resume this Task.")
            return
        }
        if (!host.review.compareAndSet(review, Review.Starting)) return
        val wasOnline = host.reviewOnline.value
        host.reviewOnline.value = true
        val started = try {
            startForegroundService(Intent(this, ReviewService::class.java).putExtra(REVIEW_TASK_ID, review.id)) != null
        } catch (_: RuntimeException) {
            false
        }
        if (!started) {
            host.reviewOnline.value = wasOnline
            host.review.compareAndSet(Review.Starting, review)
            notice("Android blocked the review. Try again while Inquiry is open.")
        }
    }

    private fun confirmCancel(id: String) {
        AlertDialog.Builder(this)
            .setTitle("Cancel this Task?")
            .setNegativeButton("Keep Task", null)
            .setPositiveButton("Cancel Task") { _, _ ->
                change {
                    val accepted = inquiry.cancel(id)
                    val review = host.review.value as? Review.Paused
                    if (accepted && review?.id == id && host.review.compareAndSet(review, Review.Idle)) {
                        getSystemService(NotificationManager::class.java).cancel(PAUSED_NOTICE)
                    }
                    replaceHandle(id, inquiry.get(id))
                    host.refreshRecoveryNotice()
                    notice(if (accepted) "Cancellation requested." else "This Task can no longer be cancelled.")
                }
            }.show()
    }

    private suspend fun replaceHandle(id: String, handle: TaskHandle?) {
        if (selected != id || section == Section.Tasks || section == Section.Access) return
        if (task !== handle) {
            task = handle
            handle?.let(::attach)
        }
        trace = inquiry.traces.get(id)
        renderTask()
    }

    private fun change(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        lastState = null
        renderTask()
        screen.launch {
            try {
                block()
            } catch (_: IOException) {
                notice("Could not save the change. Try again.")
            } finally {
                busy = false
                lastState = null
                renderTask()
            }
        }
    }

    private fun openHost(id: String) {
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(INSPECTOR_TASK_ID, id)
        })
        finish()
    }

    private fun notice(message: String) {
        feedback.text = message
        feedback.visibility = View.VISIBLE
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value + .5f).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun LinearLayout.columnWithPadding(horizontal: Int, vertical: Int) = column().apply {
        setPadding(dp(horizontal), dp(vertical), dp(horizontal), dp(vertical))
        this@columnWithPadding.addView(this)
    }

    private fun LinearLayout.label(value: String, size: Float = 15f, color: Int = ink, bold: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            this@label.addView(this)
        }

    private fun LinearLayout.heading(value: String) {
        label(value, 19f, ink, true).apply {
            setPadding(0, dp(12), 0, dp(7))
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }
    }

    private fun LinearLayout.identifier(value: String) {
        label(value, 12f, muted).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
    }

    private fun LinearLayout.card(block: LinearLayout.() -> Unit) {
        val card = column().apply {
            background = surface(Color.WHITE, line)
            setPadding(dp(15), dp(12), dp(15), dp(12))
            block()
        }
        addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun LinearLayout.action(value: String, outlined: Boolean = false, click: () -> Unit) =
        Button(context).apply {
            text = value
            isAllCaps = false
            setTextColor(if (outlined) accent else Color.WHITE)
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.rgb(103, 157, 160)),
                surface(if (outlined) tint else accent), null,
            )
            minHeight = dp(48)
            setOnClickListener { click() }
            this@action.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }

    private fun LinearLayout.tab(value: String, selected: Boolean, dark: Boolean = false, click: () -> Unit) {
        Button(context).apply {
            text = value
            isAllCaps = false
            isSelected = selected
            textSize = 14f
            val foreground = if (dark && !selected) Color.WHITE else ink
            setTextColor(foreground)
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.rgb(103, 157, 160)),
                surface(if (selected) tint else if (dark) ink else Color.WHITE), null,
            )
            minHeight = dp(48)
            setPadding(dp(5), 0, dp(5), 0)
            setOnClickListener { click() }
            this@tab.addView(this, LinearLayout.LayoutParams(0, -2, 1f).apply {
                topMargin = dp(8)
                marginEnd = dp(4)
            })
        }
    }

    private fun surface(fill: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(10).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private companion object {
        val ink = Color.rgb(25, 44, 60)
        val paper = Color.rgb(239, 245, 246)
        val line = Color.rgb(211, 225, 227)
        val accent = Color.rgb(0, 98, 96)
        val muted = Color.rgb(67, 90, 105)
        val tint = Color.rgb(221, 241, 237)
        const val EXPORT_TRACE = 58
    }
}

private data class TaskRow(val id: String, val instruction: String, val status: String)
