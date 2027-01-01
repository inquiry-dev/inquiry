package io.github.inquirydev

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView

internal fun chooseTargetApp(
    activity: Activity,
    host: String,
    details: String,
    candidates: List<UrlCandidate>,
    suggestedApp: String?,
    reply: (UrlCandidate?) -> Unit,
    prompt: String = "Choose which app receives this link.",
): Dialog = UrlDialog(activity, host, "Choose an app", reply).apply {
    label(prompt)
    detail(details)
    val selectedApp = candidates.firstOrNull { it.packageName == suggestedApp }
    if (selectedApp != null) label("The model suggested ${selectedApp.packageName}. Confirm or choose another app.")
    val choices = RadioGroup(context)
    panel.addView(choices)
    val byId = candidates.associateBy { View.generateViewId() }
    for ((id, app) in byId) {
        choices.addView(radio().apply {
            this.id = id
            text = "${app.packageName}\nApp name: ${app.label}"
            textDirection = View.TEXT_DIRECTION_LTR
            minHeight = dp(56)
        })
    }
    byId.entries.firstOrNull { it.value === selectedApp }?.let { choices.check(it.key) }
    val confirm = actions("Cancel", "Use this app") { byId[choices.checkedRadioButtonId] }
    confirm.isEnabled = choices.checkedRadioButtonId != -1
    choices.setOnCheckedChangeListener { _, id -> confirm.isEnabled = id in byId }
}

internal fun grantTargetApp(
    activity: Activity,
    host: String,
    details: String?,
    target: UrlCandidate,
    reply: (ApprovalScope?) -> Unit,
): Dialog = UrlDialog(activity, host, "Target App Grant", reply).apply {
    label("Allow $host to act on this app?")
    recipient(target)
    if (details == null) {
        label("This Grant covers supported actions for this app installation. Each screen read still requires your confirmation.")
    } else {
        detail(details)
    }
    val choices = RadioGroup(context)
    panel.addView(choices)
    val scopes = listOf(ApprovalScope.Task to "This task", ApprovalScope.Always to "Always allow")
        .associateBy { View.generateViewId() }
    for ((id, scope) in scopes) {
        choices.addView(radio().apply {
            this.id = id
            text = scope.second
            minHeight = dp(48)
        })
    }
    choices.check(scopes.keys.first())
    label("You can revoke a saved Grant. Switching apps still requires your confirmation.")
    actions("Reject", "Grant access") { scopes[choices.checkedRadioButtonId]?.first }
}

internal fun confirmTargetAppRead(
    activity: Activity,
    host: String,
    target: UrlCandidate,
    screenshot: Boolean,
    overlay: Boolean,
    reply: (Unit?) -> Unit,
): Dialog = UrlDialog(activity, host, if (screenshot) "Capture visible screen" else "Read visible screen", reply).apply {
    label(if (screenshot) "Capture one visible synthetic screen?" else "Read one visible synthetic screen?")
    recipient(target)
    if (screenshot) label("The image is checked on this device before it can be sent to the model.")
    label("After confirming, switch to the target app yourself within 30 seconds.")
    if (overlay) label("In Logistics, answer the Inquiry SDK question and review any Grant. Approve one read before Inquiry looks at screen content.")
    actions("Cancel", when {
        screenshot -> "Capture once"
        overlay -> "Prepare read"
        else -> "Read once"
    }) { Unit }
}

internal fun confirmLogisticsAction(
    activity: Activity,
    host: String,
    target: UrlCandidate,
    kind: UiActionKind,
    reply: (Unit?) -> Unit,
): Dialog = UrlDialog(activity, host, "Operate Logistics screen", reply).apply {
    label("Perform one approved ${kind.name} operation in the synthetic Logistics app?")
    recipient(target)
    label("After confirming, switch to the target app yourself within 30 seconds, or let Inquiry open it when you choose open_app. In Logistics, review the Grant and the action preview in the Inquiry SDK overlay.")
    actions("Cancel", "Prepare action") { Unit }
}

internal fun resumePausedRead(
    activity: Activity,
    host: String,
    target: UrlCandidate,
    reason: UiOperationPause,
    reply: (Unit?) -> Unit,
    checksScreen: Boolean,
): Dialog = UrlDialog(activity, host, "Screen reading paused", reply).apply {
    label(reason.explanation)
    recipient(target)
    label(if (checksScreen) {
        "Handle the current screen yourself. When you can return to Logistics, tap Continue, then switch to " +
            "the app within 30 seconds. Reading the screen still needs a fresh approval."
    } else "Handle the current screen yourself. Continue here when you can return to Logistics for a fresh approval.")
    actions("Cancel", "Continue") { Unit }
}

internal fun resumeSensitiveScreen(
    activity: Activity,
    host: String,
    target: UrlCandidate,
    reason: SensitiveScreenReason,
    reply: (Unit?) -> Unit,
    checksScreen: Boolean,
): Dialog = UrlDialog(activity, host, "Sensitive screen", reply).apply {
    label(reason.explanation)
    recipient(target)
    label(if (checksScreen) {
        "Finish this step yourself. When you have left the sensitive screen, return here, tap Continue, " +
            "then switch to the app within 30 seconds."
    } else "Finish this step yourself. When you have left the sensitive screen, return here and continue.")
    actions("Cancel", "Continue") { Unit }
}

internal fun confirmTargetTakeover(
    activity: Activity,
    host: String,
    details: String,
    target: UrlCandidate,
    reply: (Unit?) -> Unit,
    prompt: String = "Switch to this app and open the link?",
): Dialog = UrlDialog(activity, host, "Screen Takeover", reply).apply {
    label(prompt)
    target(target, details)
    label("Return to $host when you’re ready.")
    actions("Cancel", "Switch apps") { Unit }
}

internal fun approveDataTransfer(
    activity: Activity,
    host: String,
    instruction: String,
    target: UrlCandidate,
    handoff: Handoff,
    reply: (Unit?) -> Unit,
): Dialog = UrlDialog(activity, host, "Data Transfer Approval", reply).apply {
    label("Allow this app to receive the data below once?")
    label("Receiving app").setTypeface(null, Typeface.BOLD)
    recipient(target)
    label("Original task").setTypeface(null, Typeface.BOLD)
    detail(instruction.visibleText())
    label("Data to transfer").setTypeface(null, Typeface.BOLD)
    label(if (handoff.name == HandoffAction.ShareFile.toolName) "Read-only copy of a file registered in this Conversation."
        else "Proposed by the model. Original source unverified.", 14f)
    for ((name, value) in handoff.fields) {
        label(if (value.isEmpty()) "$name (empty)" else name, 14f)
        if (value.isNotEmpty()) detail(value.visibleText())
    }
    val modelExplanation = handoff.proposal.modelExplanation
    if (!modelExplanation.isNullOrBlank()) {
        label("Model explanation", 14f).setTypeface(null, Typeface.BOLD)
        detail(modelExplanation.take(512).visibleText() + if (modelExplanation.length > 512) "…" else "")
    }
    actions("Reject", "Allow once") { Unit }
}

private val hiddenTextTypes = setOf(
    Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt(),
)

private fun String.visibleText() = buildString {
    for (character in this@visibleText) {
        when {
            character == '\n' -> append(character)
            character == '\\' -> append("\\\\")
            character.isISOControl() || Character.getType(character) in hiddenTextTypes ->
                append("\\u").append(character.code.toString(16).padStart(4, '0'))
            else -> append(character)
        }
    }
}

private class UrlDialog<T : Any>(
    activity: Activity,
    host: String,
    title: String,
    private val reply: (T?) -> Unit,
) : Dialog(activity) {
    private val ink = Color.rgb(25, 40, 55)
    private val accent = Color.rgb(0, 94, 101)
    private var blockedTouch = false
    val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(22), dp(24), dp(18))
        setBackgroundColor(Color.WHITE)
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(false)
        setOnCancelListener { reply(null) }
        if (Build.VERSION.SDK_INT >= 31) requireNotNull(window).setHideOverlayWindows(true)
        label(host, 14f, accent).setTypeface(null, Typeface.BOLD)
        label(title, 24f).setTypeface(null, Typeface.BOLD)
        setContentView(ScrollView(context).apply { addView(panel) })
    }

    override fun onStart() {
        super.onStart()
        val width = minOf(dp(420), context.resources.displayMetrics.widthPixels - dp(32))
        window?.setLayout(width, WRAP_CONTENT)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) blockedTouch = false
        if (blockedTouch) return true
        val obscured = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        if (event.flags and obscured != 0) {
            // Cancel a press started before an overlay appeared, then ignore the rest of that gesture.
            blockedTouch = true
            val cancel = MotionEvent.obtain(event)
            try {
                cancel.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
            } finally {
                cancel.recycle()
            }
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    fun dp(size: Int) = (size * context.resources.displayMetrics.density).toInt()

    fun radio() = RadioButton(context).apply {
        textSize = 16f
        setTextColor(ink)
        buttonTintList = ColorStateList.valueOf(accent)
    }

    fun label(value: String, size: Float = 16f, color: Int = ink) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        setPadding(0, dp(4), 0, dp(8))
        panel.addView(this)
    }

    fun recipient(app: UrlCandidate) {
        label(app.packageName, 18f).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            setTypeface(null, Typeface.BOLD)
        }
        label("App name: ${app.label}", 14f)
    }

    fun target(app: UrlCandidate, url: String) {
        recipient(app)
        detail(url)
    }

    fun detail(url: String) {
        label(url).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            setBackgroundColor(Color.rgb(237, 245, 245))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
    }

    fun actions(cancel: String, confirm: String, choice: () -> T?): Button {
        val row = LinearLayout(context).apply {
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        panel.addView(row)
        fun button(title: String, primary: Boolean, click: () -> Unit) = Button(context).apply {
            text = title
            isAllCaps = false
            minHeight = dp(48)
            setTextColor(if (primary) Color.WHITE else ink)
            backgroundTintList = ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(Color.DKGRAY, if (primary) accent else Color.rgb(237, 245, 245)),
            )
            filterTouchesWhenObscured = true
            setOnClickListener { if (isShowing) click() }
            row.addView(this)
        }
        button(cancel, false) { reply(null) }
        return button(confirm, true) { choice()?.let(reply) }
    }
}
