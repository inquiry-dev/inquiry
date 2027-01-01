package io.github.inquirydev

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch

/** Collect on the main thread in a screen scope. Cancelling collection dismisses only the UI. */
suspend fun TaskHandle.showApprovals(activity: Activity) {
    state.transformWhile {
        val live = !it.isInterrupted && it.result == null
        emit(if (live) it.pendingApproval else null)
        live
    }.distinctUntilChanged()
        .collectLatest { request ->
            if (request == null) return@collectLatest
            coroutineScope {
                val dialog = ApprovalDialog(activity, request) { decision, onError ->
                    launch {
                        try {
                            respond(request.id, decision)
                        } catch (_: IOException) {
                            onError()
                        }
                    }
                }
                try {
                    dialog.show()
                    awaitCancellation()
                } finally {
                    dialog.dismiss()
                }
            }
        }
}

private class ApprovalDialog(
    activity: Activity,
    request: ApprovalRequest,
    reply: (ApprovalDecision, () -> Unit) -> Unit,
) : Dialog(activity) {
    private fun dp(size: Int) = (size * context.resources.displayMetrics.density).toInt()

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCancelable(false)
        val ink = Color.rgb(25, 40, 55)
        val accent = Color.rgb(0, 94, 101)
        fun surface(color: Int, radius: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(20))
            setBackgroundColor(Color.WHITE)
        }
        fun label(value: String, size: Float, color: Int = ink) = TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            setLineSpacing(0f, 1.1f)
            panel.addView(this)
        }
        label("Host Tool  ·  " + request.toolName, 14f, accent).setTypeface(null, Typeface.BOLD)
        label("Allow this action?", 23f).apply {
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(16))
        }
        label(request.message, 17f).apply {
            background = surface(Color.rgb(237, 245, 245), 10)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        var selection = ApprovalScope.Once
        if (request.maximum == ApprovalScope.Once) {
            label("This choice applies just once.", 14f).setPadding(0, dp(16), 0, 0)
        } else {
            label("How long should this apply?", 16f).apply {
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(20), 0, dp(4))
            }
            val group = RadioGroup(context)
            panel.addView(group)
            for (scope in ApprovalScope.entries.filter { it <= request.maximum }) {
                group.addView(RadioButton(context).apply {
                    id = View.generateViewId()
                    text = when (scope) {
                        ApprovalScope.Once -> "Just once"
                        ApprovalScope.Task -> "This task"
                        ApprovalScope.Always -> "Always"
                    }
                    textSize = 16f
                    setTextColor(ink)
                    buttonTintList = android.content.res.ColorStateList.valueOf(accent)
                    minHeight = dp(48)
                    setPadding(dp(8), 0, 0, 0)
                    setOnCheckedChangeListener { _, checked -> if (checked) selection = scope }
                    isChecked = scope == ApprovalScope.Once
                })
            }
            val reminder = if (request.maximum == ApprovalScope.Always) {
                "This task and Always allow other uses of this tool, even if the details change. Always stays on until revoked."
            } else {
                "This task allows other uses of this tool until the task ends, even if the details change."
            }
            label(reminder, 14f, Color.DKGRAY)
        }

        val error = label("Could not save your choice. Try again.", 14f, Color.rgb(160, 30, 30))
        error.visibility = View.GONE
        val actions = LinearLayout(context).apply {
            gravity = Gravity.END
            setPadding(0, dp(20), 0, 0)
        }
        panel.addView(actions)
        fun action(title: String, primary: Boolean, decision: () -> ApprovalDecision) {
            actions.addView(Button(context).apply {
                text = title
                textSize = 16f
                isAllCaps = false
                minHeight = dp(48)
                minWidth = dp(108)
                background = surface(if (primary) accent else Color.WHITE, 12)
                setTextColor(if (primary) Color.WHITE else ink)
                setOnClickListener { reply(decision()) { error.visibility = View.VISIBLE } }
            })
        }
        action("Reject", false) { ApprovalDecision.Reject }
        action("Allow", true) { ApprovalDecision.Allow(selection) }
        setContentView(ScrollView(context).apply { addView(panel) })
    }
}
