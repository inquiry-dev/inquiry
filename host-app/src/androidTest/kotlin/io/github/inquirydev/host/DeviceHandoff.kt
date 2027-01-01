package io.github.inquirydev.host

import android.accessibilityservice.AccessibilityService
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskResult
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue

/** Screen helpers for tests that hand data to the receiver in the separately installed test APK. */
internal val instrumentation: Instrumentation get() = InstrumentationRegistry.getInstrumentation()
internal val host get() = instrumentation.targetContext
internal val receiver get() =
    ComponentName(instrumentation.context.packageName, HandoffReceiver::class.java.name)

/** Records every Intent the Host App sends to another package while [block] runs. */
internal fun <T> recordingLaunches(block: (List<Intent>) -> T): T {
    val launches = CopyOnWriteArrayList<Intent>()
    val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            val app = intent.component?.packageName ?: intent.`package`
            // The test itself starts MainActivity through the same Instrumentation.
            if (intent.component?.className != MainActivity::class.java.name &&
                app != "androidx.test.core" && intent.component?.className?.startsWith("androidx.test.") != true
            ) launches.add(Intent(intent))
            return null
        }
    }
    instrumentation.addMonitor(monitor)
    return try {
        block(launches)
    } finally {
        instrumentation.removeMonitor(monitor)
    }
}

/** Generous, because a loaded emulator can take tens of seconds to draw. Only a failure waits this long. */
internal const val WAIT_MILLIS = 60_000L

internal fun await(failure: String, condition: () -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + WAIT_MILLIS
    while (!condition()) {
        assertTrue(failure, SystemClock.uptimeMillis() < deadline)
        SystemClock.sleep(50)
    }
}

internal fun nodeContaining(text: String, app: String? = null): AccessibilityNodeInfo {
    var found: AccessibilityNodeInfo? = null
    try {
        await("Could not find $text") {
            found = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)
                ?.firstOrNull { it.isVisibleToUser && (app == null || it.packageName.toString() == app) }
            found != null
        }
    } catch (missing: AssertionError) {
        val window = instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()
        val shown = window?.let { screenTexts(it).take(12) }
        throw AssertionError("${missing.message}. Active window $window shows $shown", missing)
    }
    return checkNotNull(found)
}

/**
 * Clicks once. The result is ignored: a loaded device can report failure for a click it then delivers,
 * and a second attempt would look for a control that is already gone. Callers wait for the effect.
 */
internal fun click(text: String, app: String? = null) {
    nodeContaining(text, app).performAction(AccessibilityNodeInfo.ACTION_CLICK)
}

/** Every text in the active window of [app], in layout order, including text scrolled out of view. */
internal fun screenTexts(app: String = host.packageName): List<String> {
    val texts = mutableListOf<String>()
    fun visit(node: AccessibilityNodeInfo) {
        node.text?.let { texts.add(it.toString()) }
        for (index in 0 until node.childCount) node.getChild(index)?.let(::visit)
    }
    instrumentation.uiAutomation.rootInActiveWindow
        ?.takeIf { it.packageName.toString() == app }?.let(::visit)
    return texts
}

internal fun back() {
    instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
}

internal fun openApproval() {
    click("Grant access")
    click("Switch apps")
    nodeContaining("Data Transfer Approval")
}

internal fun TaskHandle.finished(): TaskResult = runBlocking { withTimeout(WAIT_MILLIS) { awaitResult() } }

/** Leaves the receiver once it is on screen. Back sent earlier would reach the Host App instead. */
internal fun closeReceiver(marker: String) {
    nodeContaining(marker, receiver.packageName)
    back()
    awaitGone(marker)
}

internal fun awaitGone(text: String, app: String = receiver.packageName) {
    await("Still showing $text") {
        instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)
            ?.any { it.isVisibleToUser && it.packageName.toString() == app } == false
    }
}
