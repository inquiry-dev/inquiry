@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.inquirydev.UiOperationCapability
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.ModelImage
import io.github.inquirydev.screenshotFixture
import java.util.concurrent.Executor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** Android service entry point for the optional NON_PLAY module. */
class ScreenObservationService : AccessibilityService() {
    private var pending: PendingRead? = null

    override fun onServiceConnected() {
        if (UiOperationCapability.query(this) == UiOperationCapability.Available) connected = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val request = pending ?: return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventTime < request.armedAt) return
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
        when (val transition = awaitTransition(target)) {
            is Transition.Protected -> { { Observation("waiting_for_user", transition.reason, target.packageName) } }
            is Transition.Target -> { { observe(target, transition.windowId) } }
            null -> null
        }

    @JvmSynthetic
    internal suspend fun awaitScreenshot(reader: ScopedScreenshotReader): (suspend () -> CheckedTargetAppScreen)? =
        when (val transition = awaitTransition(screenshotFixture, freshEvent = true)) {
            is Transition.Protected -> suspend {
                Observation("waiting_for_user", transition.reason, screenshotFixture.packageName).checked()
            }
            is Transition.Target -> suspend { checkScreenshot(transition.windowId, reader) }
            null -> null
        }

    private suspend fun awaitTransition(target: ComponentName, freshEvent: Boolean = false): Transition? =
        withContext(Dispatchers.Main.immediate) {
            if (connected !== this@ScreenObservationService || pending != null) return@withContext null
            val request = PendingRead(target, if (freshEvent) SystemClock.uptimeMillis() else 0L)
            pending = request
            try {
                if (!setTransitionEvents(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, target.packageName)) {
                    return@withContext null
                }
                if (deviceLocked()) Transition.Protected("system_authentication")
                else request.signal.receiveCatching().getOrNull()
            } finally {
                pending = null
                request.signal.close()
                if (connected === this@ScreenObservationService) setTransitionEvents(0, target.packageName)
            }
        }

    private suspend fun checkScreenshot(id: Int, reader: ScopedScreenshotReader): CheckedTargetAppScreen {
        if (Build.VERSION.SDK_INT < 34) return Observation("unavailable").checked()
        fun verify() = if (reader.isCurrent(this)) {
            observe(screenshotFixture, id, forScreenshot = true)
        } else Observation("unavailable")
        val read = verify()
        if (read.status != "observed") return read.checked()
        val session = reader.session() ?: return Observation("unavailable", "ocr_initialization_failed").checked()
        val source = TargetWindowScreenshot(read, ::verify) { captureWindow(id, read.markers) }
        return try {
            session.check(source)
        } finally {
            source.disarm()
        }
    }

    @android.annotation.TargetApi(34)
    private suspend fun captureWindow(id: Int, markers: List<ScreenMarker>): TargetWindowCapture {
        val bounds = try {
            withTargetWindow(id) { Rect().also(it::getBoundsInScreen) }
        } catch (_: ProtectedWindow) {
            return TargetWindowCapture.Failed("protected_window")
        } ?: return TargetWindowCapture.Failed("window_changed")
        val localMarkers = markers.map { marker ->
            ScreenMarker(marker.number, Rect(marker.bounds).apply { offset(-bounds.left, -bounds.top) })
        }
        return suspendCancellableCoroutine { continuation ->
            val requestedAt = SystemClock.uptimeMillis()
            try {
                takeScreenshotOfWindow(id, imageExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val image = screenshot.hardwareBuffer.use { buffer ->
                            if (!continuation.isActive || screenshot.timestamp < requestedAt ||
                                buffer.width != bounds.width() || buffer.height != bounds.height() ||
                                buffer.width.toLong() * buffer.height > 12_000_000
                            ) return@use null
                            try {
                                val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                    ?: return@use null
                                try {
                                    hardware.copy(Bitmap.Config.ARGB_8888, true)
                                } finally {
                                    hardware.recycle()
                                }
                            } catch (_: RuntimeException) {
                                null
                            } catch (_: OutOfMemoryError) {
                                null
                            }
                        }
                        if (image == null) {
                            continuation.resume(TargetWindowCapture.Failed("capture_failed"))
                        } else {
                            continuation.resume(TargetWindowCapture.Frame(image, localMarkers)) { _, frame, _ ->
                                (frame as TargetWindowCapture.Frame).bitmap.recycle()
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        val reason = when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "protected_window"
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "capture_interval"
                            ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "window_changed"
                            else -> "capture_failed"
                        }
                        continuation.resume(TargetWindowCapture.Failed(reason))
                    }
                })
            } catch (_: RuntimeException) {
                continuation.resume(TargetWindowCapture.Failed("capture_failed"))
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

    private fun observe(component: ComponentName, windowId: Int, forScreenshot: Boolean = false): Observation {
        val targetPackage = component.packageName
        return try {
            val result = withTargetWindow(windowId) { window ->
                val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
                if (root == null) {
                    Observation("waiting_for_user", "protected_window", targetPackage)
                } else AndroidNode(root, targetPackage, windowId).use {
                    val app = packageManager.getApplicationInfo(targetPackage, 0)
                    VisibleScreen.observe(it, targetPackage, app.loadLabel(packageManager).toString(), forScreenshot)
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

    private class PendingRead(val target: ComponentName, val armedAt: Long) {
        val signal = Channel<Transition>(1)
    }

    private sealed interface Transition {
        data class Target(val windowId: Int) : Transition
        data class Protected(val reason: String) : Transition
    }

    private class ProtectedWindow(val reason: String) : RuntimeException()

    /** A bitmap can be acquired once, during the consented read under the current Grant. */
    private class TargetWindowScreenshot(
        private val read: Observation,
        private val verify: () -> Observation,
        private val take: suspend () -> TargetWindowCapture,
    ) : ScreenshotWindow {
        private var open = true
        private var captured = false

        override suspend fun capture(): TargetWindowCapture {
            if (!open || captured) return TargetWindowCapture.Failed("window_changed")
            captured = true
            return take()
        }

        override fun validate(): CheckedTargetAppScreen? {
            if (!open) return failed("window_changed")
            val current = verify()
            return when {
                current.status == "waiting_for_user" -> current.checked()
                current != read -> failed("window_changed")
                else -> null
            }
        }

        override fun sensitive(reason: String): CheckedTargetAppScreen =
            Observation("waiting_for_user", reason, read.app).checked()

        override fun failed(reason: String, allowTree: Boolean): CheckedTargetAppScreen =
            if (allowTree && !read.imageOnly) read.copy(reason = reason).checked()
            else Observation("unreadable", reason, read.app).checked()

        override fun checkedImage(image: ModelImage): CheckedTargetAppScreen =
            read.copy(status = "screenshot_observed").checked(image)

        fun disarm() { open = false }
    }

    internal companion object {
        @get:JvmSynthetic
        @Volatile var connected: ScreenObservationService? = null
            private set

        private val systemPackages = setOf("android", "com.android.systemui")
        private val systemAuthentication = Regex("biometric|keyguard|confirmdevicecredential", RegexOption.IGNORE_CASE)
        private val imageExecutor = Executor { Dispatchers.Default.dispatch(EmptyCoroutineContext, it) }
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
    override val screenBounds get() = Rect().also(node::getBoundsInScreen)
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
