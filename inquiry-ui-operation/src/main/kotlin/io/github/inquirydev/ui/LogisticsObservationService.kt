package io.github.inquirydev.ui

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.inquirydev.UiOperationCapability
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first

internal const val LOGISTICS_ACTIVITY = "$LOGISTICS_PACKAGE.LogisticsActivity"

/** Registered with Android only in the optional NON_PLAY AAR. */
class LogisticsObservationService : AccessibilityService() {
    private val targetWindows = MutableSharedFlow<Int>(extraBufferCapacity = 1)

    override fun onServiceConnected() {
        if (UiOperationCapability.query(this) == UiOperationCapability.Available) connected = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (targetWindows.subscriptionCount.value == 0) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.packageName?.toString() == LOGISTICS_PACKAGE &&
            event.className?.toString() == LOGISTICS_ACTIVITY && event.windowId >= 0
        ) {
            targetWindows.tryEmit(event.windowId)
        }
    }

    override fun onInterrupt() { targetWindows.tryEmit(-1) }

    override fun onUnbind(intent: Intent): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        targetWindows.tryEmit(-1)
        if (connected === this) connected = null
    }

    // Only transition metadata is observed while the User switches apps.
    internal suspend fun awaitRead(): (() -> Observation)? {
        val window = targetWindows.first()
        if (window < 0 || connected !== this) return null
        return { observe(window) }
    }

    private fun observe(windowId: Int): Observation {
        if (getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) {
            return Observation("waiting_for_user", "system_authentication", LOGISTICS_PACKAGE)
        }
        return try {
            val result = withTargetWindow(windowId) { window ->
                val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
                root?.let { AndroidNode(it, windowId).use(LogisticsTree::observe) }
                    ?: Observation("unreadable")
            }
            if (result == null || withTargetWindow(windowId) { true } != true) {
                Observation("unexpected_screen")
            } else {
                result
            }
        } catch (_: RuntimeException) {
            Observation("unreadable")
        }
    }

    @Suppress("DEPRECATION")
    private fun <T> withTargetWindow(id: Int, block: (AccessibilityWindowInfo) -> T): T? {
        if (connected !== this || UiOperationCapability.query(this) != UiOperationCapability.Available) return null
        val displays = windowsOnAllDisplays
        try {
            val windows = displays[Display.DEFAULT_DISPLAY] ?: return null
            val target = windows.singleOrNull {
                it.id == id && it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive && it.isFocused
            } ?: return null
            val targetBounds = Rect().also(target::getBoundsInScreen)
            if (targetBounds.isEmpty) return null
            for (other in windows) {
                if (other.id == id || other.layer < target.layer) continue
                val bounds = Rect().also(other::getBoundsInScreen)
                if (Rect.intersects(bounds, targetBounds) &&
                    (other.type != AccessibilityWindowInfo.TYPE_SYSTEM || !insideSystemBar(bounds))
                ) return null
            }
            return block(target)
        } finally {
            for (index in 0 until displays.size()) displays.valueAt(index).forEach { it.recycle() }
        }
    }

    private fun insideSystemBar(window: Rect): Boolean {
        val display = getSystemService(WindowManager::class.java)?.maximumWindowMetrics ?: return false
        val frame = display.bounds
        val bars = display.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
        return frame.contains(window) && (
            window.right <= frame.left + bars.left ||
                window.bottom <= frame.top + bars.top ||
                window.left >= frame.right - bars.right ||
                window.top >= frame.bottom - bars.bottom
            )
    }

    internal companion object {
        @Volatile var connected: LogisticsObservationService? = null
            private set
    }
}

private class AndroidNode(private val node: AccessibilityNodeInfo, private val window: Int) : VisibleNode {
    override val id: String? get() = node.viewIdResourceName?.let {
        when {
            it.startsWith("$LOGISTICS_PACKAGE:id/") -> it.substringAfter('/')
            it == "android:id/content" -> null
            else -> it
        }
    }
    override val visible get() = node.isVisibleToUser
    override val sensitive get() = node.isPassword || node.isEditable ||
        (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)
    override val protectedWindow get() = node.extras.getBoolean("$LOGISTICS_PACKAGE.PROTECTED_WINDOW")
    override val inTargetWindow get() = node.windowId == window && node.packageName?.toString() == LOGISTICS_PACKAGE
    override val enabled get() = node.isEnabled
    override val container get() = node.className?.toString() in containers && !node.isClickable && !node.isLongClickable
    override val childCount get() = node.childCount
    override fun child(index: Int): VisibleNode? {
        val child = if (Build.VERSION.SDK_INT >= 33) node.getChild(index, 0) else node.getChild(index)
        return child?.let { AndroidNode(it, window) }
    }

    @Suppress("DEPRECATION")
    override fun close() = node.recycle()

    private companion object {
        val containers = setOf("android.view.ViewGroup", "android.widget.FrameLayout", "com.android.internal.policy.DecorView",
            "android.widget.LinearLayout", "android.widget.ScrollView")
    }
}
