package io.github.inquirydev.ui

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

/** Android service entry point for the optional NON_PLAY module. */
class ScreenObservationService : AccessibilityService() {
    private var pending: PendingRead? = null

    override fun onServiceConnected() {
        if (UiOperationCapability.query(this) == UiOperationCapability.Available) connected = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val request = pending ?: return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val source = event.packageName?.toString()
        val name = event.className?.toString()
        when {
            deviceLocked() -> request.signal.trySend(Transition.Protected("system_authentication"))
            source in systemPackages && name?.let(systemAuthentication::containsMatchIn) == true ->
                request.signal.trySend(Transition.Protected("system_authentication"))
            source == request.target.packageName && name == request.target.className && event.windowId >= 0 ->
                request.signal.trySend(Transition.Target(event.windowId))
        }
    }

    override fun onInterrupt() { pending?.signal?.close() }

    override fun onUnbind(intent: Intent): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        pending?.signal?.close()
        if (connected === this) connected = null
    }

    // During an explicitly armed read, subscribe to transition metadata for the target and
    // framework authentication only. Release the subscription before inspecting any nodes.
    internal suspend fun awaitRead(target: ComponentName): (() -> Observation)? =
        withContext(Dispatchers.Main.immediate) {
            if (connected !== this@ScreenObservationService || pending != null) return@withContext null
            val request = PendingRead(target)
            pending = request
            val transition = try {
                if (!setTransitionEvents(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, target.packageName)) {
                    return@withContext null
                }
                if (deviceLocked()) Transition.Protected("system_authentication")
                else request.signal.receiveCatching().getOrNull()
            } finally {
                pending = null
                request.signal.close()
                if (connected === this@ScreenObservationService) setTransitionEvents(0, target.packageName)
            } ?: return@withContext null
            return@withContext {
                when (transition) {
                    is Transition.Protected -> Observation("waiting_for_user", transition.reason, target.packageName)
                    is Transition.Target -> observe(target, transition.windowId)
                }
            }
        }

    private fun setTransitionEvents(types: Int, targetPackage: String): Boolean {
        val info = serviceInfo ?: return false
        serviceInfo = info.apply {
            eventTypes = types
            packageNames = if (types == 0) arrayOf(targetPackage) else (systemPackages + targetPackage).toTypedArray()
        }
        return true
    }

    private fun deviceLocked(): Boolean = getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false

    private fun observe(component: ComponentName, windowId: Int): Observation {
        val targetPackage = component.packageName
        return try {
            val result = withTargetWindow(windowId) { window ->
                val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
                if (root == null) {
                    Observation("waiting_for_user", "protected_window", targetPackage)
                } else AndroidNode(root, targetPackage, windowId).use {
                    val app = packageManager.getApplicationInfo(targetPackage, 0)
                    VisibleScreen.observe(it, targetPackage, app.loadLabel(packageManager).toString())
                }
            } ?: Observation("unexpected_screen")
            if (result.status != "observed") return result
            if (withTargetWindow(windowId) { true } == true) result else Observation("unexpected_screen")
        } catch (protected: ProtectedWindow) {
            Observation("waiting_for_user", protected.reason, targetPackage)
        } catch (_: RuntimeException) {
            Observation("unreadable")
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            Observation("unavailable")
        }
    }

    @Suppress("DEPRECATION")
    private fun <T> withTargetWindow(id: Int, block: (AccessibilityWindowInfo) -> T): T? {
        if (connected !== this || UiOperationCapability.query(this) != UiOperationCapability.Available) return null
        if (deviceLocked()) throw ProtectedWindow("system_authentication")
        val displays = windowsOnAllDisplays
        try {
            val windows = displays[Display.DEFAULT_DISPLAY] ?: return null
            val target = windows.singleOrNull { it.id == id && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val targetBounds = target?.let { Rect().also(it::getBoundsInScreen) }
            var obscured = false
            for (other in windows) {
                if (other.id == id || (target != null && other.layer < target.layer)) continue
                val bounds = Rect().also(other::getBoundsInScreen)
                val overlaps = targetBounds?.let { Rect.intersects(bounds, it) } ?: other.isActive
                if (!overlaps) continue
                if (other.type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                    if (insideSystemBar(bounds)) continue
                    throw ProtectedWindow("protected_window")
                }
                obscured = true
            }
            if (obscured || target == null || targetBounds?.isEmpty != false ||
                !target.isActive || !target.isFocused
            ) return null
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

    private class PendingRead(val target: ComponentName) {
        val signal = Channel<Transition>(1)
    }

    private sealed interface Transition {
        data class Target(val windowId: Int) : Transition
        data class Protected(val reason: String) : Transition
    }

    private class ProtectedWindow(val reason: String) : RuntimeException()

    internal companion object {
        @Volatile var connected: ScreenObservationService? = null
            private set

        private val systemPackages = setOf("android", "com.android.systemui")
        private val systemAuthentication = Regex("biometric|keyguard|confirmdevicecredential", RegexOption.IGNORE_CASE)
    }
}

private class AndroidNode(
    private val node: AccessibilityNodeInfo,
    private val targetPackage: String,
    private val window: Int,
) : VisibleNode {
    override val id get() = node.viewIdResourceName?.takeUnless { it == "android:id/content" }
    override val text get() = node.text?.toString()
    override val description get() = node.contentDescription?.toString()
    override val hint get() = node.hintText?.toString()
    @Suppress("DEPRECATION")
    override val state get() = node.stateDescription?.toString() ?: when {
        node.isChecked -> "checked"
        node.isCheckable -> "unchecked"
        node.isSelected -> "selected"
        else -> null
    }
    override val visible get() = node.isVisibleToUser
    override val sensitive get() = node.isPassword || node.isEditable ||
        (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)
    override val protectedWindow get() = node.extras.getBoolean(UiOperation.PROTECTED_WINDOW_EXTRA)
    override val unreadableScreen get() = node.extras.getBoolean(UiOperation.UNREADABLE_SCREEN_EXTRA)
    override val inTargetWindow get() = node.windowId == window && node.packageName?.toString() == targetPackage
    override val enabled get() = node.isEnabled
    override val type get() = when {
        node.isHeading -> "Heading"
        node.className?.toString() in roles -> roles.getValue(node.className.toString())
        node.isCheckable -> "Checkable control"
        node.isClickable -> "Control"
        container -> "Group"
        else -> "Text"
    }
    override val container get() = node.className?.toString() in containers && !node.isClickable && !node.isLongClickable
    override val childCount get() = node.childCount
    override fun child(index: Int): VisibleNode? {
        val child = if (Build.VERSION.SDK_INT >= 33) node.getChild(index, 0) else node.getChild(index)
        return child?.let { AndroidNode(it, targetPackage, window) }
    }

    @Suppress("DEPRECATION")
    override fun close() = node.recycle()

    private companion object {
        val roles = mapOf(
            "android.widget.Button" to "Button",
            "android.widget.ImageButton" to "Image button",
            "android.widget.ImageView" to "Image",
            "android.widget.CheckBox" to "Checkbox",
            "android.widget.RadioButton" to "Radio button",
            "android.widget.Switch" to "Switch",
            "android.widget.TextView" to "Text",
        )
        val containers = setOf("android.view.ViewGroup", "android.widget.FrameLayout", "android.widget.LinearLayout",
            "android.widget.ScrollView", "com.android.internal.policy.DecorView")
    }
}
