@file:OptIn(io.github.inquirydev.InternalUiOperationApi::class)

package io.github.inquirydev.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.LogisticsScreenChoice
import io.github.inquirydev.TargetAppReadConsent
import io.github.inquirydev.UserQuestion
import java.util.UUID

/** Service-owned windows. Only the approval panel receives input. */
internal class ConsentOverlay(
    private val context: Context,
    private val windows: WindowManager,
    private val bounds: Rect,
    private val consent: TargetAppReadConsent,
    accent: Int,
    stop: () -> Unit,
) : AutoCloseable {
    private val windowTitlePrefix = "Inquiry SDK ${UUID.randomUUID()}"
    private val accentColor = accent
    private var contentBounds: Rect? = null
    private var panelBounds: Rect? = null
    private val frame = View(context).apply {
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(dp(4), accent)
        }
        isSoundEffectsEnabled = false
    }
    private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(context).apply { addView(body) }
    private val actions = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = GradientDrawable().apply {
            setColor(Color.rgb(248, 251, 255))
            setStroke(dp(3), accent)
        }
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = "Inquiry SDK\nUI Operation active"
                textSize = 16f
                setTextColor(Color.rgb(16, 35, 54))
                setTypeface(typeface, Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(button("Stop & pause", false, stop))
        })
        addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        addView(actions)
    }

    fun preparing() = content("Preparing Logistics read")

    fun grant(reply: (ApprovalScope?) -> Unit) {
        content("Target App Grant", "Allow supported reads for this installation? Every read still requires approval.")
        actionRow(
            button("Reject", false) { reply(null) },
            button("Grant for this task", true) { reply(ApprovalScope.Task) },
        )
        actionRow(button("Always allow", false) { reply(ApprovalScope.Always) })
    }

    fun question(question: UserQuestion, reply: (LogisticsScreenChoice) -> Unit) {
        content("Question from Inquiry", plain(question.prompt))
        LogisticsScreenChoice.entries.chunked(2).forEach { row ->
            actionRow(*row.map { choice -> button(choice.label, false) { reply(choice) } }.toTypedArray())
        }
    }

    fun approval(reply: (Boolean) -> Unit) {
        content("Read visible screen")
        body.label("Agent explanation", 13, bold = true)
        body.label(consent.explanation?.let(::plain) ?: "No explanation supplied.")
        body.label("External data", 13, bold = true)
        body.label("Allow Inquiry to read the visible labels in the outlined screen once?")
        actionRow(button("Approve one read", true) { reply(true) })
    }

    fun actionApproval(preview: ActionPreview, reply: (Boolean) -> Unit) {
        // Outline the actual addressed field/control (union with the submit control for a
        // combined type-and-submit) from its verified visible bounds, not the whole
        // screen. Display only: the action itself is performed on the numbered node.
        val addressed = preview.targetBounds?.let { target ->
            preview.submitBounds?.let { submit -> Rect(target).apply { union(submit) } } ?: Rect(target)
        }
        focusTarget(addressed)
        content("UI Operation action")
        body.label("Agent explanation", 13, bold = true)
        body.label(consent.explanation?.let(::plain) ?: "No explanation supplied.")
        body.label("External data", 13, bold = true)
        body.label("Receiving app: ${plain(consent.target)} (${consent.packageName})")
        body.label(plain(preview.targetLabel))
        if (preview.inputText != null) {
            body.label("Actual field: ${plain(preview.targetLabel)} (${preview.targetId ?: "no id"})")
            // The exact full input, verbatim: this approval covers only this text in this field.
            body.label("Text to enter: ${preview.inputText}")
        }
        body.label("Effects", 13, bold = true)
        preview.effects.forEach { effect -> body.label(plain(effect)) }
        if (preview.requiresOnce) {
            body.label("Approve once — this approval is never remembered.", 13, bold = true)
        }
        actionRow(button(if (preview.requiresOnce) "Approve once" else "Approve action", true) { reply(true) })
    }

    private fun content(title: String, prompt: String? = null) {
        body.removeAllViews()
        actions.removeAllViews()
        scroll.scrollTo(0, 0)
        body.label(title, 19, bold = true)
        if (prompt != null) body.label(prompt)
        body.label("SDK-verified facts", 13, bold = true)
        body.label("Host app · ${plain(consent.host)}\nTarget app · ${plain(consent.target)}\n${consent.packageName}")
        body.label("Your task", 13, bold = true)
        body.label(plain(consent.instruction))
    }

    private fun actionRow(vararg buttons: Button) {
        actions.addView(LinearLayout(context).apply {
            buttons.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
        })
    }

    /**
     * Narrows the outline frame to [addressed] (expanded by a few dp so the stroke sits
     * outside the control) and, if the bottom panel would cover that control, moves the
     * panel to the top of the content area so the addressed target stays visible. A null,
     * empty, or off-content rect keeps the whole-window outline. Display only.
     */
    private fun focusTarget(addressed: Rect?) {
        if (!frameAdded || addressed == null || addressed.isEmpty) return
        val content = contentBounds ?: return
        val expanded = Rect(addressed).apply { inset(-dp(4), -dp(4)) }
        if (!Rect.intersects(expanded, content)) return
        try {
            (frame.background as? GradientDrawable)?.setStroke(dp(6), accentColor)
            applyRect(frame, expanded, "outline", WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        } catch (_: RuntimeException) {
            return
        }
        val panelRect = panelBounds
        if (panelAdded && panelRect != null && Rect.intersects(expanded, panelRect)) {
            val moved = Rect(panelRect.left, content.top, panelRect.right, content.top + panelRect.height())
            try {
                applyRect(panel, moved, "consent", 0)
                panelBounds = moved
            } catch (_: RuntimeException) {
                // Keep the original panel position; the outline still marks the target.
            }
        }
    }

    /** Mutates the live layout params in place, then asks the window manager to relayout. */
    private fun applyRect(view: View, rect: Rect, name: String, flags: Int) {
        val newParams = params(rect, name, flags)
        val current = view.layoutParams as? WindowManager.LayoutParams
        if (current != null) {
            current.x = newParams.x
            current.y = newParams.y
            current.width = newParams.width
            current.height = newParams.height
            windows.updateViewLayout(view, current)
        } else {
            view.layoutParams = newParams
            windows.updateViewLayout(view, newParams)
        }
    }

    private var panelAdded = false
    private var frameAdded = false
    val isShowing get() = panel.isAttachedToWindow && panel.isShown && frame.isAttachedToWindow && frame.isShown

    fun show(): Boolean {
        return try {
            val display = windows.maximumWindowMetrics
            val bars = display.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            // Rect.inset with four sides is public only from API 31.
            val content = display.bounds.let {
                Rect(it.left + bars.left, it.top + bars.top, it.right - bars.right, it.bottom - bars.bottom)
            }
            if (!content.intersect(bounds)) return false
            val panelHeight = minOf(dp(410), content.height() * 3 / 5)
            if (content.width() < dp(280) || panelHeight < dp(300)) return false
            contentBounds = Rect(content)
            windows.addView(frame, params(bounds, "outline",
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE))
            frameAdded = true
            val panelBounds = Rect(content.left, content.bottom - panelHeight, content.right, content.bottom)
            this.panelBounds = Rect(panelBounds)
            windows.addView(panel, params(panelBounds, "consent", 0))
            panelAdded = true
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    /** Whether a window event's class is that of one of the two overlay windows. */
    fun announces(className: String?): Boolean = className != null &&
        (className == frame.accessibilityClassName.toString() || className == panel.accessibilityClassName.toString())

    fun owns(window: AccessibilityWindowInfo): Boolean = isPanel(window) ||
        window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && window.title?.toString() == "$windowTitlePrefix outline"

    fun isPanel(window: AccessibilityWindowInfo): Boolean =
        window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && window.title?.toString() == "$windowTitlePrefix consent"

    override fun close() {
        try {
            if (panelAdded) {
                panelAdded = false
                remove(panel)
            }
        } finally {
            if (frameAdded) {
                frameAdded = false
                remove(frame)
            }
        }
    }

    private fun remove(view: View) {
        view.visibility = View.GONE
        try {
            windows.removeViewImmediate(view)
        } catch (_: IllegalArgumentException) {
            // The service or display can detach the window during shutdown.
        }
    }

    private fun params(rect: Rect, name: String, moreFlags: Int) =
        WindowManager.LayoutParams(rect.width(), rect.height(), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or moreFlags,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = rect.left
            y = rect.top
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setTitle("$windowTitlePrefix $name")
        }

    private fun LinearLayout.label(value: String, size: Int = 15, bold: Boolean = false) {
        addView(TextView(context).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(Color.rgb(16, 35, 54))
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(2), 0, dp(2))
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        })
    }

    private fun button(label: String, primary: Boolean, answer: () -> Unit) = TouchConsentButton(context, answer).apply {
        text = label
        isAllCaps = false
        minHeight = dp(52)
        setTextColor(if (primary) Color.WHITE else Color.rgb(16, 35, 54))
        backgroundTintList = ColorStateList.valueOf(if (primary) Color.rgb(0, 86, 107) else Color.rgb(218, 234, 243))
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun plain(value: String) = value.take(600).replace(unsafeText, " ")

    private companion object {
        val unsafeText = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
    }
}

/** No click listener or accessibility action can answer the prompt. */
private class TouchConsentButton(context: Context, private val answer: () -> Unit) : Button(context) {
    private var tracking = false

    init {
        filterTouchesWhenObscured = true
        isLongClickable = false
    }

    override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
        val obscured = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        if (event.flags and obscured != 0 || !super.onFilterTouchEventForSecurity(event)) {
            tracking = false
            isPressed = false
            return false
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val inside = event.x >= 0 && event.y >= 0 && event.x < width && event.y < height
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> tracking = inside && isEnabled && event.pointerCount == 1
            MotionEvent.ACTION_MOVE -> tracking = tracking && inside && event.pointerCount == 1
            MotionEvent.ACTION_UP -> {
                val accepted = tracking && inside && isEnabled
                tracking = false
                isPressed = false
                if (accepted) answer()
                return true
            }
            else -> tracking = false
        }
        isPressed = tracking
        return true
    }
}
