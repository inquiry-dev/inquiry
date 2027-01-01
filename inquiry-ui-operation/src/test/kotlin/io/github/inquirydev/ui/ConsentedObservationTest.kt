@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui

import kotlinx.serialization.json.buildJsonObject
import kotlinx.coroutines.CompletableDeferred
import io.github.inquirydev.ModelImage
import io.github.inquirydev.CheckedTargetAppScreen
import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Dialog
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.Display
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView
import io.github.inquirydev.AnswerResult
import io.github.inquirydev.HostUiKind
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.UiOperationCapability
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowAccessibilityWindowInfo
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, shadows = [ConsentedObservationTest.ServiceConnection::class])
@Suppress("DEPRECATION")
class ConsentedObservationTest {
    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun reorderingIdenticallyLabelledRowsAfterPreviewRequiresRereadWithoutEitherClick() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host, "dev.inquiry.logistics", "LogisticsActivity")
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            val clicks = mutableListOf<String>()
            val inquiry = Inquiry(host, mapOf("fixture" to {
                ToolModelClient { request, emit ->
                    val previous = request.history.lastOrNull()
                    when (previous?.call?.name) {
                        null -> emit(ModelOutput.Call(ToolCall("read", "read_fixture", "{}")))
                        "read_fixture" -> emit(ModelOutput.Call(ToolCall("open", "operate_fixture",
                            """{"action":"click","number":2,"consequential":false}""")))
                        else -> emit(ModelOutput.Text(previous.result.value.toString()))
                    }
                    TokenUsage(1, 1)
                }
            }))
            UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture", emptySet()) { true }
            inquiry.tools.hostUi.attach(host)
            val task = inquiry.submit(TaskRequest("Open the first order", "fixture",
                integrations = setOf("read_fixture", "operate_fixture"), allowedApps = setOf(target.packageName),
                targetApps = mapOf("read_fixture" to target.packageName, "operate_fixture" to target.packageName)))
            try {
                fun showRows(swapped: Boolean = false) {
                    await { service.serviceInfo.eventTypes != 0 }
                    val ids = if (swapped) listOf("blue", "red") else listOf("red", "blue")
                    showWindow(service, target, "Orders", sendEvent = !swapped, rows = ids) { clicks += it }
                    await { overlayWindows().isNotEmpty() }
                    exposeOverlayWindows(service)
                }
                click("Read visible screen", "Prepare read")
                showRows()
                tapOverlay(service, "Grant for this task")
                tapOverlay(service, "Order list")
                tapOverlay(service, "Approve one read")
                click("Operate Logistics screen", "Prepare action")
                showRows()
                await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
                // No accessibility event warns the service. The numbered text is unchanged.
                showRows(swapped = true)
                tapOverlay(service, "Approve action")
                await { task.state.value.result != null }
                val result = (task.state.value.result as TaskResult.Completed).text
                assertEquals(emptyList<String>(), clicks)
                assertTrue(result, result.contains("screen_changed_reread"))
                assertTrue(result, result.contains("\"executed\":false"))
            } finally {
                if (task.state.value.result == null) {
                    runBlocking { inquiry.cancel(task.id) }
                    await { task.state.value.result != null }
                }
                service.onDestroy()
            }
        }
    }

    private fun tapOverlay(service: AccessibilityService, label: String) {
        fun button() = overlayWindows().flatMap(::labels).singleOrNull { it.text == label }
        await { (button()?.width ?: 0) > 0 }
        exposeOverlayWindows(service)
        touch(checkNotNull(button()))
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun stopDuringAnApprovedWaitBlocksReadbackAndModelUntilContinue() = checkPause(waitMillis = 3_000)

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun stopWhileWaitingForAStableTreeBlocksModelUntilContinue() = checkPause(waitMillis = 0)

    @Implements(AccessibilityWindowInfo::class)
    class CountingWindow : ShadowAccessibilityWindowInfo() {
        companion object {
            var reads = 0
            var onRead: ((Int) -> Unit)? = null
        }

        @Implementation
        override fun getRoot(): AccessibilityNodeInfo? = super.getRoot()?.also {
            reads++
            onRead?.invoke(reads)
        }
    }

    private fun checkPause(waitMillis: Int) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host, "dev.inquiry.logistics", "LogisticsActivity")
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            val calls = AtomicInteger()
            val inquiry = Inquiry(host, mapOf("fixture" to {
                ToolModelClient { request, emit ->
                    if (calls.incrementAndGet() == 1) {
                        emit(ModelOutput.Call(ToolCall("act", "operate_fixture",
                            """{"action":"wait","wait_millis":$waitMillis,"consequential":false}""")))
                    } else {
                        emit(ModelOutput.Text(request.history.last().result.value.toString()))
                    }
                    TokenUsage(1, 1)
                }
            }))
            UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture", emptySet()) { true }
            inquiry.tools.hostUi.attach(host)
            val task = inquiry.submit(TaskRequest("Wait for the order status", "fixture",
                integrations = setOf("operate_fixture"), allowedApps = setOf(target.packageName),
                targetApps = mapOf("operate_fixture" to target.packageName)))
            try {
                click("Operate Logistics screen", "Prepare action")
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target, "Before pause")
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                tapOverlay(service, "Grant for this task")
                await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
                // Queue a real touch for the first main-loop turn after the desired sample.
                // Polling for the button after advancing the clock can miss the entire 200 ms wait.
                val stop = overlayWindows().flatMap(::labels).single { it.text == "Stop & pause" }
                val expectedReads = CountingWindow.reads + if (waitMillis == 0) 2 else 1
                var tapped = false
                CountingWindow.onRead = { count ->
                    if (count == expectedReads) {
                        Handler(Looper.getMainLooper()).post {
                            check(stop.isAttachedToWindow && stop.width > 0)
                            touch(stop)
                            tapped = true
                        }
                    }
                }
                try {
                    tapOverlay(service, "Approve action")
                    await { tapped && overlayWindows().isEmpty() }
                } finally {
                    CountingWindow.onRead = null
                }
                showWindow(service, target, "After pause", sendEvent = false)
                shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
                await { task.state.value.pendingHostUi?.kind == HostUiKind.UiOperationPaused ||
                    task.state.value.result != null }
                assertEquals("No model request before Continue", 1, calls.get())
                assertEquals("No tree read before Continue", expectedReads, CountingWindow.reads)
                assertEquals("ui_operation_paused", task.state.value.pendingHostUi?.category)
                assertEquals(0, service.serviceInfo.eventTypes)
                // Continue is tapped in the Host App; the User then returns to the Target App.
                shadowOf(service).setWindows(emptyList())
                click("Screen reading paused", "Continue")
                inquiry.tools.hostUi.detach(host)
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target, "After pause")
                await { CountingWindow.reads > expectedReads }
                inquiry.tools.hostUi.attach(host)
                await { task.state.value.result != null }
                val result = (task.state.value.result as TaskResult.Completed).text
                assertTrue(result.contains("\"handoff\":\"completed\""))
                assertFalse(result.contains("After pause"))
                assertEquals(2, calls.get())
            } finally {
                if (task.state.value.result == null) {
                    runBlocking { inquiry.cancel(task.id) }
                    await { task.state.value.result != null }
                }
                service.onDestroy()
            }
        }
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun logisticsReadRequiresAnUnobscuredTouchInTheSdkOverlay() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host, "dev.inquiry.logistics", "LogisticsActivity")
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                val toolOutput = AtomicInteger()
                val inquiry = Inquiry(host, mapOf("fixture" to {
                    ToolModelClient { request, emit ->
                        val previous = request.history.lastOrNull()
                        if (previous == null) emit(ModelOutput.Call(ToolCall("read", "read_fixture",
                            """{"explanation":"I need the delivery status to answer your request."}""")))
                        else {
                            toolOutput.incrementAndGet()
                            emit(ModelOutput.Text("${previous.userAnswer?.text}\n${previous.result.value}"))
                        }
                        TokenUsage(1, 1)
                    }
                }))
                UiOperation.install(host, inquiry, "read_fixture", target) { true }
                inquiry.tools.hostUi.attach(host)
                val request = TaskRequest("Check synthetic order A17", "fixture",
                    integrations = setOf("read_fixture"), allowedApps = setOf(target.packageName),
                    targetApps = mapOf("read_fixture" to target.packageName))
                val task = inquiry.submit(request)
                val fixture = logisticsPage(host)
                val deliveryStatus = labels(fixture).single { it.text == "Held at depot" }.text.toString()
                fun openTarget() {
                    click("Read visible screen", "Prepare read")
                    await { service.serviceInfo.eventTypes != 0 }
                    inquiry.tools.hostUi.detach(host)
                }
                fun overlayLabel(text: String, handle: TaskHandle = task): TextView {
                    fun buttons() = overlayWindows().flatMap(::labels)
                    await { buttons().any { it.text == text || (text == "Grant for this task" && it.text == "Approve one read") } ||
                        handle.state.value.pendingHostUi?.kind in setOf(HostUiKind.UiOperationPaused, HostUiKind.SensitiveScreen) ||
                        handle.state.value.result != null }
                    val view = buttons().singleOrNull { it.text == text }
                        ?: error("Expected on-target $text after entering Logistics: ${handle.state.value}")
                    exposeOverlayWindows(service)
                    await { view.width > 0 }
                    assertTrue(buttons().any { it.text == "Stop & pause" })
                    return view
                }
                fun answerQuestion(handle: TaskHandle = task) {
                    val choice = overlayLabel("Order details", handle)
                    val question = checkNotNull(handle.state.value.pendingQuestion)
                    assertEquals("Which Logistics screen are you checking?", question.prompt)
                    assertEquals(AnswerResult.NoLongerPending, runBlocking {
                        handle.answer(question.id, "Order details")
                    })
                    choice.performClick()
                    touch(choice, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
                    assertEquals(question.id, handle.state.value.pendingQuestion?.id)
                    touch(choice)
                    await { handle.state.value.pendingQuestion == null }
                    assertEquals(question.id, handle.state.value.steps.flatMap { it.userAnswers }.last().questionId)
                }
                fun showConsent(expose: Boolean = true, handle: TaskHandle = task): List<TextView> {
                    showWindow(service, target, deliveryStatus, includeTree = false)
                    if (!expose) {
                        await { overlayWindows().isNotEmpty() }
                        return emptyList()
                    }
                    overlayLabel("Preparing Logistics read", handle)
                    answerQuestion(handle)
                    overlayLabel("Approve one read", handle)
                    val views = overlayWindows().flatMap(::labels)
                    assertTrue(views.any { it.text == "SDK-verified facts" })
                    assertTrue(views.any { it.text == "Check synthetic order A17" })
                    assertTrue(views.any { it.text == "Agent explanation" })
                    assertTrue(views.any { it.text == "I need the delivery status to answer your request." })
                    return views
                }
                fun expectPaused(kind: HostUiKind, title: String, reason: String, frame: String? = null) {
                    await { task.state.value.pendingHostUi?.kind == kind || task.state.value.result != null }
                    assertNull(task.state.value.result)
                    assertEquals(kind, task.state.value.pendingHostUi?.kind)
                    assertEquals(0, service.serviceInfo.eventTypes)
                    assertTrue(overlayWindows().isEmpty())
                    assertEquals(0, toolOutput.get())
                    val notifications = host.getSystemService(NotificationManager::class.java)
                    await { notifications.activeNotifications.isNotEmpty() }
                    val notice = notifications.activeNotifications.single().notification
                    assertTrue(notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString().startsWith("Return to"))
                    inquiry.tools.hostUi.attach(host)
                    val dialog = dialog(title)
                    assertTrue(notifications.activeNotifications.isEmpty())
                    assertTrue(labels(dialog.window!!.decorView).any { it.text == reason })
                    if (frame != null) captureDialog(frame, dialog)
                    click(title, "Continue")
                }
                // Navigate the old Host-only flow too so the regression reaches the target window.
                await { task.state.value.pendingHostUi?.kind in setOf(HostUiKind.TargetAppGrant, HostUiKind.ScreenTakeover) }
                val oldHostGrant = task.state.value.pendingHostUi?.kind == HostUiKind.TargetAppGrant
                if (oldHostGrant) click("Target App Grant", "Grant access")
                captureDialog("01-host-confirm", dialog("Read visible screen"))
                assertEquals(0, service.serviceInfo.eventTypes)
                assertTrue(overlayWindows().isEmpty())
                openTarget()
                showWindow(service, target, deliveryStatus, includeTree = oldHostGrant)
                if (!oldHostGrant) {
                    await { overlayWindows().flatMap(::labels).any { it.text == "Preparing Logistics read" } }
                    captureTarget("02-active", fixture)
                    exposeOverlayWindows(service)
                }
                val grant = overlayLabel("Grant for this task")
                assertEquals(HostUiKind.UiOperationGrant, task.state.value.pendingHostUi?.kind)
                captureTarget("02-grant", fixture)
                grant.performClick()
                touch(grant, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
                assertEquals(HostUiKind.UiOperationGrant, task.state.value.pendingHostUi?.kind)
                assertThrows(IllegalArgumentException::class.java) {
                    inquiry.registerTargetAppReader("alternate_reader", "Read Logistics", target, { true }) {
                        { error("A Host callback must never read Logistics") }
                    }
                }
                assertEquals(HostUiKind.UiOperationGrant, task.state.value.pendingHostUi?.kind)
                touch(grant)
                val abandonedChoice = overlayLabel("Order details")
                val abandonedId = checkNotNull(task.state.value.pendingQuestion).id
                captureTarget("03-question", fixture)
                sendTransition(service, ComponentName("test.synthetic.other", "test.synthetic.other.Window"), 9)
                touch(abandonedChoice)
                expectPaused(HostUiKind.UiOperationPaused, "Screen reading paused",
                    "The expected Logistics window changed or is covered.")
                assertNull(task.state.value.pendingQuestion)
                assertEquals(AnswerResult.NoLongerPending, runBlocking { task.answer(abandonedId, "Order details") })
                assertTrue(task.state.value.steps.flatMap { it.userAnswers }.isEmpty())

                openTarget()
                showWindow(service, target, deliveryStatus, includeTree = false)
                overlayLabel("Preparing Logistics read")
                val freshChoice = overlayLabel("Order details")
                val freshId = checkNotNull(task.state.value.pendingQuestion).id
                assertFalse(freshId == abandonedId)
                touch(abandonedChoice)
                touch(grant)
                assertEquals(freshId, task.state.value.pendingQuestion?.id)
                answerQuestion()
                overlayLabel("Approve one read")
                assertFalse(freshChoice.isAttachedToWindow || freshChoice.isShown)
                val first = overlayWindows().flatMap(::labels)
                captureTarget("02-consent", fixture)
                val approve = first.single { it.text == "Approve one read" }
                approve.performClick()
                touch(approve, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
                touch(approve, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
                touch(approve, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED, obscuredMove = true)
                assertNull(task.state.value.result)
                assertTrue(approve.isAttachedToWindow)
                touch(first.single { it.text == "Stop & pause" })
                expectPaused(HostUiKind.UiOperationPaused, "Screen reading paused", "You paused screen reading.", "03-paused")

                openTarget()
                sendTransition(service, ComponentName("com.android.systemui", "android.hardware.biometrics.BiometricPrompt"), 4)
                expectPaused(HostUiKind.SensitiveScreen, "Sensitive screen", "Android requires you to authenticate.")

                openTarget()
                val outOfScope = showConsent().single { it.text == "Approve one read" }
                sendTransition(service, ComponentName("test.synthetic.other", "test.synthetic.other.Window"), 9)
                touch(outOfScope)
                expectPaused(HostUiKind.UiOperationPaused, "Screen reading paused",
                    "The expected Logistics window changed or is covered.", "04-window-change")

                openTarget()
                showConsent(expose = false)
                expectPaused(HostUiKind.UiOperationPaused, "Screen reading paused",
                    "Inquiry could not safely show the approval over Logistics.", "05-overlay-unavailable")

                openTarget()
                val current = showConsent().single { it.text == "Approve one read" }
                captureTarget("06-fresh-consent", fixture)
                showWindow(service, target, deliveryStatus, sendEvent = false)
                exposeOverlayWindows(service)
                touch(current)
                touch(current)
                await { task.state.value.result != null || task.state.value.pendingHostUi?.kind in
                    setOf(HostUiKind.UiOperationPaused, HostUiKind.SensitiveScreen) }
                if (task.state.value.result == null) {
                    inquiry.tools.hostUi.attach(host)
                    val fallback = dialog(if (task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen)
                        "Sensitive screen" else "Screen reading paused")
                    error(labels(fallback.window!!.decorView).map { it.text }.toString())
                }
                val completed = (task.state.value.result as TaskResult.Completed).text
                assertTrue(completed.contains("Held at depot"))
                assertTrue(completed.startsWith("Order details\n"))
                assertFalse(completed.contains("Approve one read"))
                assertFalse(current.isAttachedToWindow)
                assertEquals(1, toolOutput.get())
                assertTrue(overlayWindows().isEmpty())
                captureTarget("07-overlay-closed", fixture)

                inquiry.tools.hostUi.attach(host)
                val expiring = inquiry.submit(request.copy(approvalTimeoutMillis = 4_000L))
                try {
                    openTarget()
                    showWindow(service, target, deliveryStatus, includeTree = false)
                    overlayLabel("Preparing Logistics read", expiring)
                    touch(overlayLabel("Grant for this task", expiring))
                    answerQuestion(expiring)
                    val expired = overlayLabel("Approve one read", expiring)
                    // The consent timeout runs on Dispatchers.Main, so only the looper's virtual clock expires it.
                    assertNull(expiring.state.value.result)
                    shadowOf(Looper.getMainLooper()).idleFor(4_000, TimeUnit.MILLISECONDS)
                    await { expiring.state.value.result != null }
                    assertFalse(expired.isAttachedToWindow)
                    touch(expired)
                    assertEquals(0, service.serviceInfo.eventTypes)
                    val expiredText = (expiring.state.value.result as TaskResult.Completed).text
                    assertTrue(expiredText.contains("rejected"))
                    assertFalse(expiredText.contains(deliveryStatus))
                    assertEquals(2, toolOutput.get())
                } catch (failure: Throwable) {
                    // The Task queue is process-wide: an unfinished Task would block every later test.
                    runCatching {
                        if (expiring.state.value.result == null) {
                            runBlocking { inquiry.cancel(expiring.id) }
                            await { expiring.state.value.result != null }
                        }
                    }.onFailure(failure::addSuppressed)
                    throw failure
                }
            } finally {
                service.onDestroy()
            }
        }
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackReturnsToHostDuringStabilityDelayWithoutReadingItsTree() = checkBack { host, service ->
        sendTransition(service, host, 4)
        windowsChanged(service)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackCanReceiveWindowsChangedBeforeTheHostStateEvent() = checkBack { host, service ->
        windowsChanged(service)
        sendTransition(service, host, 4)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackStillPausesForAnUnexpectedApp() = checkBack("unexpected_window") { _, service ->
        val other = ComponentName("other.app", "other.app.Activity")
        showWindow(service, other, "Private content", windowId = 5)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackRejectsAHostEventFromBeforeDispatch() = checkBack("unexpected_window") { host, service ->
        sendTransition(service, host, 4, eventTime = 0L)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackFromOrdersStillPausesOnAHostSwitch() =
        checkBack("unexpected_window", fromHome = false) { host, service -> sendTransition(service, host, 4) }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackRequiresHostEvidenceForTheNewWindow() = checkBack("unexpected_window") { _, service ->
        windowsChanged(service)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackRechecksFocusAfterTheHostEvent() = checkBack("unexpected_window") { host, service ->
        sendTransition(service, host, 4)
        showWindow(service, ComponentName("other.app", "other.app.Activity"), "Private", sendEvent = false, windowId = 5)
        exposeOverlayWindows(service)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackCannotOverrideAnExplicitPause() = checkBack("ui_operation_paused") { host, service ->
        sendTransition(service, host, 4)
        touch(overlayWindows().flatMap(::labels).single { it.text == "Stop & pause" })
    }

    // The fixture was opened by the SDK, so Back from its first screen lands on the Home app.

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackThatLandsOnHomeEndsTheActionWithoutReadingHome() = checkBack(landsOnHome = true) { _, service ->
        windowsChanged(service)
        sendTransition(service, homeApp, 4)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackWaitsWhileTheClosingWindowHasNoContent() =
        checkBack(landsOnHome = true, emptyMillis = 600) { _, service ->
            windowsChanged(service)
            sendTransition(service, homeApp, 4)
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackToAWindowThatStaysWithoutContentIsHandedOver() =
        checkBack("protected_window", emptyMillis = 60_000) { _, _ -> }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackFromTheDetailToAWindowWithoutContentIsHandedOverAtOnce() =
        checkBack("protected_window", fromHome = false, emptyMillis = 600) { _, _ -> }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackBehindASystemWindowIsHandedOverAtOnce() =
        checkBack("protected_window", landsOnHome = true, emptyMillis = 600, covered = true) { _, service ->
            windowsChanged(service)
            sendTransition(service, homeApp, 4)
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackWaitsForHomeToAnnounceItself() = checkBack(landsOnHome = true) { _, service ->
        windowsChanged(service)
        Handler(Looper.getMainLooper()).postDelayed({ sendTransition(service, homeApp, 4) }, 600)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackFromOrdersThatLandsOnHomeAlsoEndsTheAction() =
        checkBack(fromHome = false, landsOnHome = true) { _, service ->
            windowsChanged(service)
            Handler(Looper.getMainLooper()).postDelayed({ sendTransition(service, homeApp, 4) }, 600)
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedBackRejectsAHomeEventFromBeforeDispatch() = checkBack("unexpected_window") { _, service ->
        sendTransition(service, homeApp, 4, eventTime = 0L)
    }

    // Settling can last seconds, long enough to leave for another app and come back.
    @Test
    @Config(shadows = [CountingWindow::class])
    fun anotherAppWhileAReadSettlesEndsItWithoutATree() = settlingRead { service, host, inquiry, task, target ->
        sendTransition(service, ComponentName("other.app", "other.app.Activity"), 5)
        showWindow(service, target, "Held at depot", sendEvent = false)
        assertPausedForAnotherWindow(task)
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun goingHomeWhileAReadSettlesEndsItWithoutATree() = settlingRead { service, host, inquiry, task, target ->
        sendTransition(service, homeApp, 5)
        showWindow(service, target, "Held at depot", sendEvent = false)
        assertPausedForAnotherWindow(task)
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun recentsAnnouncedLateWhileTheTargetIsInFrontDoesNotEndTheRead() = settlingRead { service, _, _, task, target ->
        showWindow(service, target, "Held at depot", sendEvent = false)
        sendTransition(service, homeApp, 5)
        await { task.state.value.result != null || task.state.value.pendingHostUi != null }
        val text = (task.state.value.result as TaskResult.Completed).text
        assertTrue(text, text.contains("Held at depot"))
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun goingHomeEndsTheReadEvenIfTheTargetIsStillListedWhenHomeIsAnnounced() = settlingRead { service, _, _, task, target ->
        showWindow(service, target, "Held at depot", sendEvent = false)
        sendTransition(service, homeApp, 5)
        shadowOf(service).setWindows(emptyList())
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        showWindow(service, target, "Held at depot", sendEvent = false)
        assertPausedForAnotherWindow(task)
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun goingHomeJustBeforeTheTargetHasSettledEndsTheRead() = settlingRead { service, _, _, task, target ->
        showWindow(service, target, "Held at depot", sendEvent = false)
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        sendTransition(service, homeApp, 5)
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        shadowOf(service).setWindows(emptyList())
        assertPausedForAnotherWindow(task)
    }

    // A starting window or dialog of the Target App itself is announced under its package.
    @Test
    @Config(shadows = [CountingWindow::class])
    fun theTargetsOwnWindowWhileAReadSettlesDoesNotEndIt() = settlingRead { service, _, _, task, target ->
        sendTransition(service, ComponentName(target.packageName, "android.widget.FrameLayout"), 3)
        showWindow(service, target, "Held at depot", sendEvent = false)
        await { task.state.value.result != null }
        val text = (task.state.value.result as TaskResult.Completed).text
        assertTrue(text, text.contains("Held at depot"))
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun aGrantRevokedWhileAReadSettlesIsTerminalWithoutReading() = settlingRead { service, _, inquiry, task, target ->
        runBlocking { inquiry.authorizations.list().forEach { assertTrue(inquiry.authorizations.revoke(it.id)) } }
        showWindow(service, target, "Held at depot", sendEvent = false)
        await { task.state.value.result != null }
        val text = (task.state.value.result as TaskResult.Completed).text
        assertTrue(text, text.contains("rejected"))
        assertEquals(0, CountingWindow.reads)
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun anotherAppWhileAScreenshotSettlesEndsItWithoutAnImage() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host, "dev.inquiry.logistics", "LogisticsActivity")
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                CountingWindow.reads = 0
                val reader = ReflectionHelpers.callConstructor(
                    ScopedScreenshotReader::class.java,
                    ReflectionHelpers.ClassParameter.from(Context::class.java, host.applicationContext),
                    ReflectionHelpers.ClassParameter.from(MutableStateFlow::class.java,
                        MutableStateFlow<ScreenshotCapability>(ScreenshotCapability.Ready)),
                )
                val scope = CoroutineScope(Dispatchers.Main)
                val screen = scope.async { checkNotNull(service.awaitScreenshot(reader))() }
                await { service.serviceInfo.eventTypes != 0 }
                shadowOf(service).setWindows(emptyList())
                sendTransition(service, target, 3)
                shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                sendTransition(service, ComponentName("other.app", "other.app.Activity"), 5)
                showWindow(service, target, "Held at depot", sendEvent = false)
                await { screen.isCompleted }
                val checked = runBlocking { screen.await() }
                assertEquals(JsonPrimitive("waiting_for_user"), checked.observation["status"])
                assertEquals(JsonPrimitive("unexpected_window"), checked.observation["reason"])
                assertNull(checked.observation["tree"])
                assertNull(checked.image)
                assertEquals(0, CountingWindow.reads)
                assertEquals(0, service.serviceInfo.eventTypes)
            } finally {
                service.onDestroy()
            }
        }
    }

    // Recognition runs after settling and can take seconds too.
    @Test
    @Config(shadows = [CountingWindow::class])
    fun anotherAppWhileAScreenshotIsCheckedDiscardsTheImage() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host, "dev.inquiry.logistics", "LogisticsActivity")
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                val reader = ReflectionHelpers.callConstructor(
                    ScopedScreenshotReader::class.java,
                    ReflectionHelpers.ClassParameter.from(Context::class.java, host.applicationContext),
                    ReflectionHelpers.ClassParameter.from(MutableStateFlow::class.java,
                        MutableStateFlow<ScreenshotCapability>(ScreenshotCapability.Ready)),
                )
                val recognized = CompletableDeferred<Unit>()
                var left: () -> String? = { null }
                var checking = false
                val scope = CoroutineScope(Dispatchers.Main)
                val screen = scope.async {
                    checkNotNull(service.awaitScreenshot(reader) { _, ended ->
                        left = ended
                        checking = true
                        recognized.await()
                        CheckedTargetAppScreen(
                            buildJsonObject { put("status", "screenshot_observed") },
                            ModelImage("image/png", "AQ=="),
                        )
                    })()
                }
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target, "Held at depot")
                await { checking }
                assertNull(left())
                sendTransition(service, ComponentName("other.app", "other.app.Activity"), 5)
                sendTransition(service, target, 3)
                assertEquals("unexpected_window", left())
                recognized.complete(Unit)
                await { screen.isCompleted }
                val checked = runBlocking { screen.await() }
                assertEquals(JsonPrimitive("waiting_for_user"), checked.observation["status"])
                assertNull(checked.image)
                assertEquals(0, service.serviceInfo.eventTypes)
            } finally {
                service.onDestroy()
            }
        }
    }

    // Core takes the Grant between arrival and the read. The same subscription covers that gap.
    @Test
    @Config(shadows = [CountingWindow::class])
    fun anotherAppBetweenArrivalAndTheTreeReadEndsItWithoutATree() = heldBeforeTheRead(treeRead) {
        sendTransition(service, otherApp, 5)
        sendTransition(service, target, 3)
        assertEndedForAnotherApp(release())
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun anotherAppBetweenArrivalAndTheCaptureEndsItWithoutAnImage() = heldBeforeTheRead(screenshotRead) {
        sendTransition(service, otherApp, 5)
        sendTransition(service, target, 3)
        assertEndedForAnotherApp(release())
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun cancellingATreeReadThatNeverRunsStopsListening() = heldBeforeTheRead(treeRead) {
        assertTrue("still listening before the read", service.serviceInfo.eventTypes != 0)
        cancel()
        await { service.serviceInfo.eventTypes == 0 }
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun cancellingACaptureThatNeverRunsStopsListening() = heldBeforeTheRead(screenshotRead) {
        assertTrue("still listening before the capture", service.serviceInfo.eventTypes != 0)
        cancel()
        await { service.serviceInfo.eventTypes == 0 }
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun anotherAppDuringTheGrantCheckEndsTheReadWithoutATree() {
        var atGrantCheck: (() -> Unit)? = null
        settlingRead(trusted = { atGrantCheck?.invoke(); true }) { service, _, _, task, target ->
            atGrantCheck = {
                atGrantCheck = null
                sendTransition(service, otherApp, 5)
                sendTransition(service, target, 3)
            }
            showWindow(service, target, "Held at depot", sendEvent = false)
            assertPausedForAnotherWindow(task)
            await { service.serviceInfo.eventTypes == 0 }
        }
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun aReadRefusedAtTheGrantCheckStopsListening() {
        var refuse = false
        var listening: Int? = null
        var connected: ScreenObservationService? = null
        settlingRead(trusted = {
            if (refuse) listening = connected?.serviceInfo?.eventTypes
            !refuse
        }) { service, _, _, task, target ->
            connected = service
            refuse = true
            showWindow(service, target, "Held at depot", sendEvent = false)
            await { task.state.value.result != null }
            val text = (task.state.value.result as TaskResult.Completed).text
            assertTrue(text, text.contains("unavailable"))
            assertEquals("listening until the guard refused",
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, listening)
            await { service.serviceInfo.eventTypes == 0 }
            assertEquals(0, CountingWindow.reads)
        }
    }

    @Test
    @Config(shadows = [CountingWindow::class])
    fun aReadWithoutAnArrivalIsUnavailableAfterThirtySecondsAndStopsListening() {
        settlingRead(arrive = false) { service, _, _, task, _ ->
            shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS)
            await { task.state.value.result != null }
            val text = (task.state.value.result as TaskResult.Completed).text
            assertTrue(text, text.contains("unavailable"))
            assertEquals(0, service.serviceInfo.eventTypes)
        }
    }

    // Back has no number, so the whole screen is compared with the one the model last read.
    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun backFromAScreenTheModelHasNotReadIsRefusedBeforeApprovalUntilItReadsAgain() =
        backAfterARead(back, back) { run ->
            repeat(2) { run.refusedOn("Order D42") }
            await { run.task.state.value.result != null }
            assertEquals(2, run.results.size)
            run.results.forEach { assertStaleBack(it) }
            assertEquals(emptyList<Int>(), run.globalActions())
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun backIsCheckedAgainWhenItIsDispatchedAndStaysRefusedUntilTheModelReadsAgain() = backAfterARead(back, back) { run ->
        run.prepareAction(screen = "Order B24")
        await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
        showWindow(run.service, run.target, "Order D42", sendEvent = false)
        exposeOverlayWindows(run.service)
        tapOverlay(run.service, "Approve action")
        await { run.results.size == 1 }
        run.refusedOn("Order D42")
        await { run.task.state.value.result != null }
        assertEquals(2, run.results.size)
        run.results.forEach { assertStaleBack(it) }
        assertEquals(emptyList<Int>(), run.globalActions())
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun backAfterARefusedNumberIsRefusedUntilTheModelReadsAgain() =
        backAfterARead(clickNumber(1), clickNumber(99), back) { run ->
            repeat(3) { run.refusedOn("Order D42") }
            await { run.task.state.value.result != null }
            assertEquals(3, run.results.size)
            assertTrue(run.results[0], run.results[0].contains("\"stale_number\""))
            assertTrue(run.results[1], run.results[1].contains("number_not_in_latest_tree"))
            assertStaleBack(run.results[2])
            assertEquals(emptyList<Int>(), run.globalActions())
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun backFromTheScreenTheModelReadIsDispatched() = backAfterARead(back) { run ->
        run.prepareAction(screen = "Order B24")
        await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
        tapOverlay(run.service, "Approve action")
        await { run.globalActions().isNotEmpty() }
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), run.globalActions())
    }

    // Only a handoff to the User forgets the screen the model last read.

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun backAfterAnApprovalThatTimedOutIsStillHeldToTheScreenTheModelRead() =
        backAfterARead(back, explainedBack, approvalTimeoutMillis = 10_000L) { run ->
            run.prepareAction(screen = "Order B24")
            await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            await { run.results.size == 1 }
            assertTrue(run.results[0], run.results[0].contains("\"rejected\""))
            run.refusedOn("Order D42")
            await { run.task.state.value.result != null }
            assertStaleBack(run.results[1])
            assertEquals(emptyList<Int>(), run.globalActions())
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun backAfterAnActionWhoseReadbackFailedIsStillHeldToTheScreenTheModelRead() =
        backAfterARead(clickNumber(2), back, rows = listOf("red")) { run ->
            // The click runs, and then no window is listed to read back.
            run.prepareAction(screen = "Order B24", rows = listOf("red")) {
                shadowOf(run.service).setWindows(emptyList())
            }
            await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
            tapOverlay(run.service, "Approve action")
            await { run.results.size == 1 }
            assertTrue(run.results[0], run.results[0].contains("\"action_failed\""))
            assertTrue(run.results[0], run.results[0].contains("\"executed\":true"))
            run.refusedOn("Order D42")
            await { run.task.state.value.result != null }
            assertStaleBack(run.results[1])
            assertEquals(emptyList<Int>(), run.globalActions())
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun backAfterABackThatLandedOnHomeIsStillHeldToTheScreenTheModelRead() =
        backAfterARead(back, back) { run ->
            (shadowOf(run.service) as ServiceConnection).afterBack = { sendTransition(run.service, homeApp, 4) }
            run.prepareAction(screen = "Order B24")
            await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
            tapOverlay(run.service, "Approve action")
            await { run.results.size == 1 }
            assertTrue(run.results[0], run.results[0].contains("\"acted\""))
            run.refusedOn("Order D42")
            await { run.task.state.value.result != null }
            assertStaleBack(run.results[1])
            assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), run.globalActions())
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun backAfterAnInterruptIsStillHeldToTheScreenTheModelRead() = backAfterARead(back) { run ->
        await { run.task.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover }
        run.service.onInterrupt()
        run.refusedOn("Order D42")
        await { run.task.state.value.result != null }
        assertStaleBack(run.results[0])
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun backAfterAHandoffAsksTheUserAboutTheLiveScreen() = backAfterARead(back) { run ->
        run.prepareAction(screen = "Order B24")
        await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
        tapOverlay(run.service, "Stop & pause")
        await { run.task.state.value.pendingHostUi?.kind == HostUiKind.UiOperationPaused }
        shadowOf(run.service).setWindows(emptyList())
        click("Screen reading paused", "Continue")
        await { run.service.serviceInfo.eventTypes != 0 }
        showWindow(run.service, run.target, "Order D42")
        await { run.task.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover }
        run.prepareAction(screen = "Order D42")
        await { run.results.size == 1 || overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
        assertEquals(emptyList<String>(), run.results)
        tapOverlay(run.service, "Approve action")
        await { run.globalActions().isNotEmpty() }
    }

    // A screen call the User refused, or let time out, is not asked about again in the same Task.

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anActionWhoseScreenTakeoverTheUserCancelledIsAnsweredRejectedWhenRepeated() =
        screenCalls("operate_fixture", back, back, explainedBack) { run ->
            click("Operate Logistics screen", "Cancel")
            run.answeredRejectedUnasked(2)
            assertEquals("{\"status\":\"cancelled\"}", run.results[0])
            // Different arguments are a different request.
            run.asksAgain("Operate Logistics screen")
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anActionWhoseApprovalTimedOutIsAnsweredRejectedWhenRepeated() =
        screenCalls("operate_fixture", back, back, explainedBack) { run ->
            run.openTarget("Operate Logistics screen", "Prepare action")
            tapOverlay(run.service, "Grant for this task")
            await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            run.answeredRejectedUnasked(2)
            assertTrue(run.results[0], run.results[0].contains("\"status\":\"rejected\""))
            run.asksAgain("Operate Logistics screen")
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aReadWhoseOverlayGrantTheUserRejectedIsAnsweredRejectedWhenRepeated() =
        screenCalls("read_fixture", "{}", "{}", explainedRead) { run ->
            run.openTarget("Read visible screen", "Prepare read")
            tapOverlay(run.service, "Reject")
            run.answeredRejectedUnasked(2)
            assertTrue(run.results[0], run.results[0].contains("\"status\":\"rejected\""))
            run.asksAgain("Read visible screen")
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aReadWhoseOverlayQuestionTimedOutIsAnsweredRejectedWhenRepeated() =
        screenCalls("read_fixture", "{}", "{}") { run ->
            run.openTarget("Read visible screen", "Prepare read")
            tapOverlay(run.service, "Grant for this task")
            await { run.task.state.value.pendingQuestion != null }
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.SECONDS)
            run.answeredRejectedUnasked(2)
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aReadWhoseOverlayApprovalTimedOutIsAnsweredRejectedWhenRepeated() =
        screenCalls("read_fixture", "{}", "{}") { run ->
            run.openTarget("Read visible screen", "Prepare read")
            tapOverlay(run.service, "Grant for this task")
            tapOverlay(run.service, "Order details")
            await { overlayWindows().flatMap(::labels).any { it.text == "Approve one read" } }
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            run.answeredRejectedUnasked(2)
        }

    @Test
    fun aReadWhoseTargetAppGrantTheUserRejectedIsAnsweredRejectedWhenRepeated() =
        screenCalls("read_fixture", "{}", "{}", overlay = false) { run ->
            click("Target App Grant", "Reject")
            run.answeredRejectedUnasked(2)
            assertEquals("{\"status\":\"rejected\"}", run.results[0])
        }

    @Test
    fun aReadWhoseTargetAppGrantTimedOutIsAnsweredRejectedWhenRepeated() =
        screenCalls("read_fixture", "{}", "{}", overlay = false) { run ->
            dialog("Target App Grant")
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            run.answeredRejectedUnasked(2)
        }

    @Test
    fun aReadWhoseScreenTakeoverTheUserCancelledIsAnsweredRejectedWhenRepeated() =
        screenCalls("read_fixture", "{}", "{}", overlay = false) { run ->
            click("Target App Grant", "Grant access")
            click("Read visible screen", "Cancel")
            run.answeredRejectedUnasked(2)
            assertEquals("{\"status\":\"cancelled\"}", run.results[0])
        }

    // Taking the Grant back is not a refusal of the call.
    @Test
    fun aReadThatFoundItsGrantRevokedIsAskedAgainWhenRepeated() =
        screenCalls("read_fixture", "{}", "{}", overlay = false) { run ->
            click("Target App Grant", "Grant access")
            click("Read visible screen", "Read once")
            await { run.service.serviceInfo.eventTypes != 0 }
            runBlocking { run.inquiry.authorizations.list().forEach { run.inquiry.authorizations.revoke(it.id) } }
            showWindow(run.service, run.target, "Held at depot")
            await { run.results.size == 1 }
            assertEquals("{\"status\":\"rejected\"}", run.results[0])
            run.asksAgain("Target App Grant")
        }

    @Test
    fun aRefusedScreenCallIsStillAnsweredRejectedAfterAProcessRestart() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host, "dev.inquiry.logistics", "LogisticsActivity")
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            val records = Files.createTempDirectory("inquiry-refused").toFile()
            val restarted = Files.createTempDirectory("inquiry-refused-restarted").toFile()
            fun inquiry(directory: File, model: ToolModelClient) =
                Inquiry(host, mapOf("fixture" to { model }), recordDirectory = directory).also {
                    UiOperation.install(host, it, "read_fixture", target, 0, "operate_fixture", emptySet()) { true }
                    it.tools.hostUi.attach(host)
                }
            fun stop(inquiry: Inquiry, task: TaskHandle) {
                val cancelled = CoroutineScope(Dispatchers.Default).async { inquiry.cancel(task.id) }
                await { cancelled.isCompleted && task.state.value.result != null }
            }
            try {
                val waiting = AtomicInteger()
                val first = inquiry(records) { request, emit ->
                    if (request.history.isEmpty()) {
                        emit(ModelOutput.Call(ToolCall("first", "operate_fixture", back)))
                    } else {
                        waiting.incrementAndGet()
                        awaitCancellation()
                    }
                    TokenUsage(1, 1)
                }
                val task = first.submit(TaskRequest("Go back", "fixture",
                    integrations = setOf("operate_fixture"), allowedApps = setOf(target.packageName),
                    targetApps = mapOf("operate_fixture" to target.packageName)))
                click("Operate Logistics screen", "Cancel")
                await { waiting.get() == 1 }
                records.copyRecursively(restarted, overwrite = true)
                stop(first, task)

                val second = inquiry(restarted) { request, emit ->
                    if (request.history.size == 1) {
                        emit(ModelOutput.Call(ToolCall("second", "operate_fixture", back)))
                    } else {
                        emit(ModelOutput.Text(request.history.last().result.error.toString()))
                    }
                    TokenUsage(1, 1)
                }
                val resumed = requireNotNull(runBlocking { second.resume(task.id) })
                try {
                    await { resumed.state.value.result != null || resumed.state.value.pendingHostUi != null }
                    assertNull("a refused call must not be asked again", resumed.state.value.pendingHostUi)
                    assertEquals("Rejected", (resumed.state.value.result as TaskResult.Completed).text)
                } finally {
                    if (resumed.state.value.result == null) stop(second, resumed)
                }
            } finally {
                service.onDestroy()
                records.deleteRecursively()
                restarted.deleteRecursively()
            }
        }
    }

    private inner class ScreenRun(
        val service: ScreenObservationService,
        val target: ComponentName,
        val inquiry: Inquiry,
        val task: TaskHandle,
        val results: List<String>,
    ) {
        fun openTarget(title: String, button: String) {
            click(title, button)
            await { service.serviceInfo.eventTypes != 0 }
            showWindow(service, target, "Order B24")
            await { overlayWindows().isNotEmpty() }
            exposeOverlayWindows(service)
        }

        /** Call [number] is answered without the User being asked anything. */
        fun answeredRejectedUnasked(number: Int) {
            // The prompts of earlier calls can still be showing when this starts.
            fun asked() = task.state.value.pendingHostUi?.takeIf { it.toolCallId == "call${number - 1}" }
            await { results.size >= number || asked()?.kind in
                setOf(HostUiKind.ScreenTakeover, HostUiKind.TargetAppGrant) }
            assertTrue("asked again: ${asked()}", results.size >= number)
            assertEquals("Rejected", results[number - 1])
        }

        fun asksAgain(title: String) {
            dialog(title)
        }
    }

    /** The model calls [tool] with each of [arguments] in turn. */
    private fun screenCalls(
        tool: String,
        vararg arguments: String,
        overlay: Boolean = true,
        block: (ScreenRun) -> Unit,
    ) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            // Only the fixed fixture package gets the SDK overlay.
            val target = if (overlay) installSyntheticTarget(host, "dev.inquiry.logistics", "LogisticsActivity")
                else installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            val results = mutableListOf<String>()
            val inquiry = Inquiry(host, mapOf("fixture" to {
                ToolModelClient { request, emit ->
                    request.history.lastOrNull()?.let { results += it.result.error ?: it.result.value.toString() }
                    if (results.size < arguments.size) {
                        emit(ModelOutput.Call(ToolCall("call${results.size}", tool, arguments[results.size])))
                    } else emit(ModelOutput.Text("done"))
                    TokenUsage(1, 1)
                }
            }))
            val names = if (overlay) setOf("read_fixture", "operate_fixture") else setOf("read_fixture")
            if (overlay) {
                UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture", emptySet()) { true }
            } else {
                UiOperation.install(host, inquiry, "read_fixture", target, isTrustedTarget = { true })
            }
            inquiry.tools.hostUi.attach(host)
            val task = inquiry.submit(TaskRequest("Check the order", "fixture",
                integrations = names, allowedApps = setOf(target.packageName),
                targetApps = names.associateWith { target.packageName },
                approvalTimeoutMillis = 10_000L, questionTimeoutMillis = 20_000L))
            try {
                block(ScreenRun(service, target, inquiry, task, results))
            } finally {
                if (task.state.value.result == null) {
                    val cancelled = CoroutineScope(Dispatchers.Default).async { inquiry.cancel(task.id) }
                    await { cancelled.isCompleted && task.state.value.result != null }
                }
                service.onDestroy()
            }
        }
    }

    private val back = """{"action":"back","consequential":false}"""

    private val explainedBack = """{"action":"back","consequential":false,"explanation":"Once more"}"""

    private val explainedRead = """{"explanation":"Once more"}"""

    private fun clickNumber(number: Int) = """{"action":"click","number":$number,"consequential":false}"""

    private fun assertStaleBack(result: String) {
        assertTrue(result, result.contains("\"stale_number\""))
        assertTrue(result, result.contains("screen_changed_reread"))
        assertTrue(result, result.contains("\"executed\":false"))
    }

    private inner class BackRun(
        val service: ScreenObservationService,
        val target: ComponentName,
        val task: TaskHandle,
        val results: List<String>,
    ) {
        fun globalActions() = (shadowOf(service) as ServiceConnection).globalActionsPerformed

        /** The next action meets [screen], which the model has not read, and no approval is asked. */
        fun refusedOn(screen: String) {
            fun approvalAsked() = overlayWindows().flatMap(::labels).any { it.text == "Approve action" }
            val before = results.size
            prepareAction(screen)
            await { results.size > before || approvalAsked() }
            assertFalse("no approval may be asked on an unread screen", approvalAsked())
        }

        /** The User opens [screen] by hand while the next action is waiting for them. */
        fun prepareAction(screen: String, rows: List<String> = emptyList(), onClick: (String) -> Unit = {}) {
            click("Operate Logistics screen", "Prepare action")
            await { service.serviceInfo.eventTypes != 0 }
            showWindow(service, target, screen, rows = rows, onClick = onClick)
            await { overlayWindows().isNotEmpty() || task.state.value.result != null }
            if (overlayWindows().isNotEmpty()) exposeOverlayWindows(service)
        }
    }

    /** The model reads order B24 under a Task Grant and then proposes [actions] in turn. */
    private fun backAfterARead(
        vararg actions: String,
        approvalTimeoutMillis: Long = Long.MAX_VALUE,
        rows: List<String> = emptyList(),
        block: (BackRun) -> Unit,
    ) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host, "dev.inquiry.logistics", "LogisticsActivity")
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            installHome(host)
            val results = mutableListOf<String>()
            val inquiry = Inquiry(host, mapOf("fixture" to {
                ToolModelClient { request, emit ->
                    val previous = request.history.lastOrNull()
                    if (previous?.call?.name == "operate_fixture") results += previous.result.value.toString()
                    when {
                        previous == null -> emit(ModelOutput.Call(ToolCall("read", "read_fixture", "{}")))
                        results.size < actions.size -> emit(ModelOutput.Call(ToolCall("act${results.size}",
                            "operate_fixture", actions[results.size])))
                        else -> emit(ModelOutput.Text("done"))
                    }
                    TokenUsage(1, 1)
                }
            }))
            UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture", emptySet()) { true }
            inquiry.tools.hostUi.attach(host)
            val task = inquiry.submit(TaskRequest("Check the order", "fixture",
                integrations = setOf("read_fixture", "operate_fixture"), allowedApps = setOf(target.packageName),
                targetApps = mapOf("read_fixture" to target.packageName, "operate_fixture" to target.packageName),
                approvalTimeoutMillis = approvalTimeoutMillis))
            try {
                click("Read visible screen", "Prepare read")
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target, "Order B24", rows = rows)
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                tapOverlay(service, "Grant for this task")
                tapOverlay(service, "Order details")
                tapOverlay(service, "Approve one read")
                block(BackRun(service, target, task, results))
            } finally {
                if (task.state.value.result == null) {
                    val cancelled = CoroutineScope(Dispatchers.Default).async { inquiry.cancel(task.id) }
                    await { cancelled.isCompleted && task.state.value.result != null }
                }
                service.onDestroy()
            }
        }
    }

    private val otherApp = ComponentName("other.app", "other.app.Activity")

    private val treeRead: suspend (ScreenObservationService, Context, ComponentName) -> suspend () -> CheckedTargetAppScreen =
        { service, _, target ->
            val read = checkNotNull(service.awaitRead(target))
            suspend { CheckedTargetAppScreen(Json.encodeToJsonElement(read()).jsonObject) }
        }

    private val screenshotRead: suspend (ScreenObservationService, Context, ComponentName) -> suspend () -> CheckedTargetAppScreen =
        { service, context, _ ->
            val reader = ReflectionHelpers.callConstructor(
                ScopedScreenshotReader::class.java,
                ReflectionHelpers.ClassParameter.from(Context::class.java, context),
                ReflectionHelpers.ClassParameter.from(MutableStateFlow::class.java,
                    MutableStateFlow<ScreenshotCapability>(ScreenshotCapability.Ready)),
            )
            checkNotNull(service.awaitScreenshot(reader) { _, _ ->
                CheckedTargetAppScreen(buildJsonObject { put("status", "screenshot_observed") },
                    ModelImage("image/png", "AQ=="))
            })
        }

    private class HeldRead(
        val service: ScreenObservationService,
        val target: ComponentName,
        val release: () -> CheckedTargetAppScreen,
        val cancel: () -> Unit,
    )

    /** Arms a read as core does and holds it after arrival, before the guarded callback runs. */
    private fun heldBeforeTheRead(
        arm: suspend (ScreenObservationService, Context, ComponentName) -> suspend () -> CheckedTargetAppScreen,
        block: HeldRead.() -> Unit,
    ) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host, "dev.inquiry.logistics", "LogisticsActivity")
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            val scope = CoroutineScope(Dispatchers.Main)
            try {
                CountingWindow.reads = 0
                var armed = false
                val guard = CompletableDeferred<Unit>()
                val reading = scope.async {
                    val read = arm(service, host.applicationContext, target)
                    armed = true
                    guard.await()
                    read()
                }
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target, "Held at depot")
                await { armed }
                HeldRead(service, target, release = {
                    guard.complete(Unit)
                    await { reading.isCompleted }
                    runBlocking { reading.await() }
                }, cancel = { reading.cancel() }).block()
            } finally {
                scope.cancel()
                service.onDestroy()
            }
        }
    }

    private fun HeldRead.assertEndedForAnotherApp(checked: CheckedTargetAppScreen) {
        assertEquals(JsonPrimitive("waiting_for_user"), checked.observation["status"])
        assertEquals(JsonPrimitive("unexpected_window"), checked.observation["reason"])
        assertNull(checked.observation["tree"])
        assertNull(checked.image)
        assertEquals(0, CountingWindow.reads)
        assertEquals(0, service.serviceInfo.eventTypes)
    }

    /** Approves a generic read, then announces the Target App before its window is listed. */
    private fun settlingRead(
        trusted: () -> Boolean = { true },
        arrive: Boolean = true,
        block: (ScreenObservationService, Activity, Inquiry, TaskHandle, ComponentName) -> Unit,
    ) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            installHome(host)
            val target = installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                val inquiry = Inquiry(host, mapOf("fixture" to {
                    ToolModelClient { request, emit ->
                        val previous = request.history.lastOrNull()
                        if (previous == null) emit(ModelOutput.Call(ToolCall("read", "read_fixture", "{}")))
                        else emit(ModelOutput.Text(previous.result.value.toString()))
                        TokenUsage(1, 1)
                    }
                }))
                UiOperation.install(host, inquiry, "read_fixture", target, isTrustedTarget = trusted)
                inquiry.tools.hostUi.attach(host)
                val task = inquiry.submit(TaskRequest("Read the synthetic shipment", "fixture",
                    allowedApps = setOf(target.packageName)))
                click("Target App Grant", "Grant access")
                click("Read visible screen", "Read once")
                await { service.serviceInfo.eventTypes == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED }
                inquiry.tools.hostUi.detach(host)
                CountingWindow.reads = 0
                shadowOf(service).setWindows(emptyList())
                if (arrive) {
                    val connection = shadowOf(service) as ServiceConnection
                    connection.windowQueries = 0
                    sendTransition(service, target, 3)
                    // The settling wait is what lists the windows.
                    await { connection.windowQueries > 0 }
                }
                try {
                    block(service, host, inquiry, task, target)
                } finally {
                    if (task.state.value.result == null) {
                        val cancelled = CoroutineScope(Dispatchers.Default).async { inquiry.cancel(task.id) }
                        await { cancelled.isCompleted && task.state.value.result != null }
                    }
                }
            } finally {
                service.onDestroy()
            }
        }
    }

    private fun assertPausedForAnotherWindow(task: TaskHandle) {
        await { task.state.value.result != null ||
            task.state.value.pendingHostUi?.kind == HostUiKind.UiOperationPaused }
        assertNull("no tree may follow an app switch", task.state.value.result)
        assertEquals("unexpected_window", task.state.value.pendingHostUi?.category)
        assertEquals(0, CountingWindow.reads)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anotherAppAfterHomeAndBeforeTheBackReadbackIsNeverRead() = checkBack(landsOnHome = true) { _, service ->
        sendTransition(service, homeApp, 4)
        showWindow(service, ComponentName("other.app", "other.app.Activity"), "Private other content", windowId = 5)
    }

    @Test fun targetListedAndFocusedAfterItsArrivalEventIsStillRead() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                val inquiry = Inquiry(host, mapOf("fixture" to {
                    ToolModelClient { request, emit ->
                        val previous = request.history.lastOrNull()
                        if (previous == null) emit(ModelOutput.Call(ToolCall("read", "read_fixture", "{}")))
                        else emit(ModelOutput.Text(previous.result.value.toString()))
                        TokenUsage(1, 1)
                    }
                }))
                UiOperation.install(host, inquiry, "read_fixture", target, isTrustedTarget = { true })
                inquiry.tools.hostUi.attach(host)
                val task = inquiry.submit(TaskRequest("Read the synthetic shipment", "fixture",
                    allowedApps = setOf(target.packageName)))
                click("Target App Grant", "Grant access")
                click("Read visible screen", "Read once")
                await { service.serviceInfo.eventTypes == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED }
                inquiry.tools.hostUi.detach(host)
                // Android announces the activity before its window is listed.
                shadowOf(service).setWindows(emptyList())
                sendTransition(service, target, 3)
                repeat(30) {
                    shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
                    Thread.sleep(10)
                }
                assertNull("the announced window is not listed yet", task.state.value.result)
                showWindow(service, target, "Held at depot", sendEvent = false)
                await { task.state.value.result != null }
                val text = (task.state.value.result as TaskResult.Completed).text
                assertTrue(text, text.contains("Held at depot"))
                assertEquals(0, service.serviceInfo.eventTypes)
            } finally {
                service.onDestroy()
            }
        }
    }

    private val homeApp = ComponentName("com.example.home", "com.example.home.Launcher")

    private fun windowsChanged(service: AccessibilityService) {
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED).apply {
            eventTime = SystemClock.uptimeMillis()
            ReflectionHelpers.setField(this, "mSourceWindowId", 4)
        })
    }

    private fun checkBack(
        expectedPause: String? = null,
        fromHome: Boolean = true,
        landsOnHome: Boolean = false,
        /** How long the Logistics window stays listed without content after Back. */
        emptyMillis: Long = 0,
        /** Whether a system window covers Logistics during that time. */
        covered: Boolean = false,
        transition: (ComponentName, AccessibilityService) -> Unit,
    ) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host, "dev.inquiry.logistics", "LogisticsActivity")
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            installHome(host)
            val calls = AtomicInteger()
            val inquiry = Inquiry(host, mapOf("fixture" to {
                ToolModelClient { request, emit ->
                    if (calls.incrementAndGet() == 1) {
                        emit(ModelOutput.Call(ToolCall("act", "operate_fixture", """{"action":"back","consequential":false}""")))
                    } else {
                        emit(ModelOutput.Text(request.history.last().result.value.toString()))
                    }
                    TokenUsage(1, 1)
                }
            }))
            UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture", emptySet()) { true }
            inquiry.tools.hostUi.attach(host)
            val task = inquiry.submit(TaskRequest("Operate Logistics", "fixture",
                integrations = setOf("operate_fixture"), allowedApps = setOf(target.packageName),
                targetApps = mapOf("operate_fixture" to target.packageName)))
            try {
                click("Operate Logistics screen", "Prepare action")
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target, if (fromHome) "Browse orders" else "Orders", home = fromHome)
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                tapOverlay(service, "Grant for this task")
                await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
                val previewReads = CountingWindow.reads
                val connection = shadowOf(service) as ServiceConnection
                var readsAtTransition = 0
                connection.afterBack = {
                    readsAtTransition = CountingWindow.reads
                    fun leave() {
                        showWindow(service, host.componentName, "Private Host content", sendEvent = false, windowId = 4)
                        exposeOverlayWindows(service)
                        transition(host.componentName, service)
                    }
                    if (emptyMillis == 0L) leave() else {
                        showWindow(service, target, "", includeTree = false, sendEvent = false)
                        exposeOverlayWindows(service, covered)
                        Handler(Looper.getMainLooper()).postDelayed(::leave, emptyMillis)
                    }
                }
                tapOverlay(service, "Approve action")
                await { task.state.value.pendingHostUi?.kind in setOf(HostUiKind.UiOperationPaused, HostUiKind.SensitiveScreen) ||
                    task.state.value.result != null }
                assertEquals("Only the pre-effect check and first stability sample", previewReads + 2, readsAtTransition)
                if (expectedPause == null) {
                    assertNull(task.state.value.pendingHostUi)
                    val text = (task.state.value.result as TaskResult.Completed).text
                    val result = Json.parseToJsonElement(text).jsonObject
                    assertEquals(JsonPrimitive("acted"), result["status"])
                    assertEquals(JsonPrimitive(true), result["accepted"])
                    assertEquals(JsonPrimitive(true), result["executed"])
                    assertEquals(JsonPrimitive(true), result["changed"])
                    assertEquals(JsonPrimitive(if (landsOnHome) "unknown" else host.packageName), result["foreground"])
                    assertNull(result["tree"])
                    assertFalse(text.contains("Private Host content"))
                    assertFalse(text.contains("Private other content"))
                    assertEquals(2, calls.get())
                } else {
                    assertEquals(if (expectedPause == "protected_window") HostUiKind.SensitiveScreen
                        else HostUiKind.UiOperationPaused, task.state.value.pendingHostUi?.kind)
                    assertEquals(expectedPause, task.state.value.pendingHostUi?.category)
                    assertEquals(1, calls.get())
                }
                assertEquals(readsAtTransition, CountingWindow.reads)
                assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), connection.globalActionsPerformed)
                assertEquals(0, service.serviceInfo.eventTypes)
                assertNull("Android 11 never widens a package filter again", service.serviceInfo.packageNames)
                assertTrue(overlayWindows().isEmpty())
            } finally {
                if (task.state.value.result == null) {
                    runBlocking { inquiry.cancel(task.id) }
                    await { task.state.value.result != null }
                }
                service.onDestroy()
            }
        }
    }

    private fun installHome(host: Activity) {
        shadowOf(host.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = homeApp.packageName
                    name = homeApp.className
                    applicationInfo = ApplicationInfo().apply { packageName = homeApp.packageName }
                }
            },
        )
    }

    private fun windowViews(): List<View> {
        val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        return ReflectionHelpers.getField(global, "mViews")
    }

    private fun overlayWindows() = windowViews().filter { view ->
        (view.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    }

    private fun logisticsPage(host: Activity) = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(24, 46, 24, 24)
        setBackgroundColor(Color.rgb(238, 246, 241))
        fun line(copy: String, size: Float, bold: Boolean = false) {
            addView(TextView(host).apply {
                text = copy
                textSize = size
                setPadding(0, 0, 0, 16)
                setTextColor(Color.rgb(20, 45, 38))
                if (bold) setTypeface(typeface, Typeface.BOLD)
            })
        }
        line("Inquiry Logistics", 31f, true)
        line("Order A17", 23f, true)
        line("Delivery status", 16f)
        line("Held at depot", 21f, true)
    }

    private fun captureTarget(name: String, fixture: View) = captureFrame(name) { canvas ->
        drawView(canvas, fixture, 0, 0, 400, 800)
        overlayWindows().forEach { view ->
            val window = view.layoutParams as WindowManager.LayoutParams
            drawView(canvas, view, window.x, window.y, window.width, window.height)
        }
    }

    private fun captureDialog(name: String, dialog: Dialog) = captureFrame(name) { canvas ->
        val view = dialog.findViewById<View>(android.R.id.content)
        val width = 364
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(760, View.MeasureSpec.AT_MOST))
        val height = view.measuredHeight
        drawView(canvas, view, 18, (800 - height) / 2, width, height)
    }

    private fun captureFrame(name: String, draw: (Canvas) -> Unit) {
        val directory = System.getenv("INQUIRY_LOGISTICS_OVERLAY_FRAMES")?.let(::File) ?: return
        directory.mkdirs()
        val frame = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888)
        try {
            frame.eraseColor(Color.rgb(217, 232, 235))
            draw(Canvas(frame))
            File(directory, "$name.png").outputStream().use {
                check(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            frame.recycle()
        }
    }

    private fun drawView(canvas: Canvas, view: View, x: Int, y: Int, width: Int, height: Int) {
        val exact = View.MeasureSpec.EXACTLY
        view.measure(View.MeasureSpec.makeMeasureSpec(width, exact), View.MeasureSpec.makeMeasureSpec(height, exact))
        view.layout(0, 0, width, height)
        canvas.save()
        canvas.translate(x.toFloat(), y.toFloat())
        view.draw(canvas)
        canvas.restore()
    }

    private fun exposeOverlayWindows(service: AccessibilityService, covered: Boolean = false) {
        val accessibility = shadowOf(service)
        val panels = overlayWindows().map { it.layoutParams as WindowManager.LayoutParams }
        val target = service.windowsOnAllDisplays[Display.DEFAULT_DISPLAY]
            .single { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        check(target.type == AccessibilityWindowInfo.TYPE_APPLICATION && target.isFocused)
        accessibility.setWindows(listOf(target) + panels.mapIndexed { index, params ->
            AccessibilityWindowInfo.obtain().also { window ->
                shadowOf(window).apply {
                    setId(20 + index)
                    setType(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)
                    setLayer(20 + index)
                    setTitle(params.title)
                    setBoundsInScreen(Rect(params.x, params.y, params.x + params.width, params.y + params.height))
                }
            }
        } + listOfNotNull(if (covered) AccessibilityWindowInfo.obtain().also { window ->
            shadowOf(window).apply {
                setId(30)
                setType(AccessibilityWindowInfo.TYPE_SYSTEM)
                setLayer(30)
                setBoundsInScreen(Rect(0, 0, 400, 800))
            }
        } else null))
    }

    @Test fun readsCurrentContentAndHandsOffNeutralIdSensitiveScreensThroughThePublicSdk() {
        Robolectric.buildActivity(Activity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            val target = installSyntheticTarget(activity)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            assertEquals(UiOperationCapability.Available, UiOperationCapability.query(service))
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                val modelResults = AtomicInteger()
                val model = ToolModelClient { request, emit ->
                    val previous = request.history.lastOrNull()
                    if (previous == null) {
                        check(request.tools.any { it.name == "read_fixture" }) { "Synthetic reader is unavailable" }
                        emit(ModelOutput.Call(ToolCall("read", "read_fixture", "{}")))
                    } else {
                        modelResults.incrementAndGet()
                        val tree = previous.result.value?.jsonObject?.get("tree")?.jsonPrimitive?.content
                        emit(ModelOutput.Text(tree ?: previous.result.error ?: previous.result.value.toString()))
                    }
                    TokenUsage(1, 1)
                }
                val inquiry = Inquiry(activity, mapOf("fixture" to { model }))
                UiOperation.install(activity, inquiry, "read_fixture", target, isTrustedTarget = { true })
                inquiry.tools.hostUi.attach(activity)
                val task = inquiry.submit(TaskRequest("Read the synthetic shipment", "fixture",
                    allowedApps = setOf(target.packageName)))
                await { task.state.value.pendingHostUi != null || task.state.value.result != null }
                assertNull(task.state.value.result)
                click("Target App Grant", "Grant access")

                fun handOff(transition: () -> Unit) {
                    click("Read visible screen", "Read once")
                    await { service.serviceInfo.eventTypes == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED }
                    inquiry.tools.hostUi.detach(activity)
                    transition()
                    await { task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen ||
                        task.state.value.result != null }
                    assertNull(task.state.value.result)
                    assertEquals(0, modelResults.get())
                    assertEquals(0, service.serviceInfo.eventTypes)
                    assertFalse(ShadowDialog.getLatestDialog().isShowing)
                    inquiry.tools.hostUi.attach(activity)
                    click("Sensitive screen", "Continue")
                }
                for (warning in listOf("Verification code", "請輸入驗證碼", "请输入验证码", "認証コード", "인증 코드")) {
                    handOff { showWindow(service, target, "Held at depot", warning) }
                }
                handOff { showWindow(service, target, "Held at depot", protectedScreen = true) }
                handOff {
                    sendTransition(service, ComponentName("com.android.systemui", "android.hardware.biometrics.BiometricPrompt"), 4)
                }

                click("Read visible screen", "Read once")
                await { service.serviceInfo.eventTypes == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED }
                inquiry.tools.hostUi.detach(activity)
                showWindow(service, target, "Held at depot")
                await { task.state.value.result != null }
                val result = task.state.value.result as TaskResult.Completed
                assertEquals("Synthetic logistics (test.synthetic.logistics)\n" +
                    "  1 Button: Held at depot [disabled]", result.text)
                assertEquals(1, modelResults.get())
                assertEquals(0, service.serviceInfo.eventTypes)
                assertNull("Android 11 never widens a package filter again", service.serviceInfo.packageNames)
            } finally {
                service.onDestroy()
            }
        }
    }

    private fun installSyntheticTarget(
        activity: Activity,
        packageId: String = "test.synthetic.logistics",
        activityName: String = "FixtureActivity",
    ): ComponentName {
        activity.applicationInfo.nonLocalizedLabel = "Inquiry"
        shadowOf(activity.application).grantPermissions(
            "android.permission.HIDE_OVERLAY_WINDOWS", "android.permission.POST_NOTIFICATIONS")
        val target = ComponentName(packageId, "$packageId.$activityName")
        val packages = shadowOf(activity.packageManager)
        packages.getInternalMutablePackageInfo(activity.packageName).signatures = arrayOf(Signature(byteArrayOf(1)))
        val app = ApplicationInfo().apply {
            packageName = packageId
            uid = 12345
            enabled = true
            nonLocalizedLabel = "Synthetic logistics"
        }
        packages.installPackage(PackageInfo().apply {
            packageName = packageId
            applicationInfo = app
            signatures = arrayOf(Signature(byteArrayOf(1)))
            firstInstallTime = 1L
            lastUpdateTime = 1L
        })
        packages.addOrUpdateActivity(ActivityInfo().apply {
            packageName = packageId
            name = target.className
            applicationInfo = app
            enabled = true
            exported = true
        })
        val service = ServiceInfo().apply {
            packageName = activity.packageName
            name = ScreenObservationService::class.java.name
            permission = Manifest.permission.BIND_ACCESSIBILITY_SERVICE
            metaData = Bundle().apply { putString("io.github.inquirydev.ui.distribution", "NON_PLAY") }
        }
        packages.addOrUpdateService(service)
        val enabled = AccessibilityServiceInfo()
        ReflectionHelpers.setField(enabled, "mResolveInfo", ResolveInfo().apply { serviceInfo = service })
        shadowOf(activity.getSystemService(AccessibilityManager::class.java)).apply {
            setEnabled(true)
            setEnabledAccessibilityServiceList(listOf(enabled))
        }
        return target
    }

    private fun showWindow(
        service: AccessibilityService,
        target: ComponentName,
        text: String,
        warning: String? = null,
        protectedScreen: Boolean = false,
        includeTree: Boolean = true,
        sendEvent: Boolean = true,
        rows: List<String> = emptyList(),
        windowId: Int = 3,
        home: Boolean = false,
        onClick: (String) -> Unit = {},
    ) {
        val window = AccessibilityWindowInfo.obtain()
        val shadowWindow = shadowOf(window)
        shadowWindow.setId(windowId)
        shadowWindow.setBoundsInScreen(Rect(0, 0, 400, 800))
        shadowWindow.setActive(true)
        shadowWindow.setFocused(true)
        shadowWindow.setType(AccessibilityWindowInfo.TYPE_APPLICATION)

        fun node(id: String, role: String) = AccessibilityNodeInfo.obtain().apply {
            packageName = target.packageName
            className = role
            viewIdResourceName = "${target.packageName}:id/$id"
            isVisibleToUser = true
            shadowOf(this).setAccessibilityWindowInfo(window)
        }

        val root = node(if (home) "fixture_home" else "new_page", "android.widget.LinearLayout").apply {
            extras.putBoolean(UiOperation.PROTECTED_WINDOW_EXTRA, protectedScreen)
        }
        shadowOf(root).addChild(node(if (home) "fixture_browse" else "fixture_delivered_a17", "android.widget.Button").apply {
            this.text = text
            isEnabled = home
            isClickable = home
        })
        if (warning != null) {
            shadowOf(root).addChild(node("neutral", "android.widget.TextView").apply { hintText = warning })
        }
        for (id in rows) {
            val row = node(id, "android.widget.LinearLayout").apply {
                isEnabled = true
                isClickable = true
                addAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            shadowOf(row).setOnPerformActionListener { _, _ -> onClick(id); true }
            shadowOf(row).addChild(node("details", "android.widget.TextView").apply { this.text = "Details" })
            shadowOf(root).addChild(row)
        }
        if (includeTree) shadowWindow.setRoot(root)
        shadowOf(service).setWindows(listOf(window))
        if (sendEvent) sendTransition(service, target, windowId)
    }

    private fun sendTransition(
        service: AccessibilityService, target: ComponentName, windowId: Int, eventTime: Long = SystemClock.uptimeMillis(),
    ) {
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            this.eventTime = eventTime
            packageName = target.packageName
            className = target.className
            ReflectionHelpers.setField(this, "mSourceWindowId", windowId)
        })
    }

    private fun labels(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun click(title: String, button: String) {
        val dialog = dialog(title)
        assertTrue(labels(dialog.window!!.decorView).single { it.text == button }.performClick())
    }

    private fun dialog(title: String): Dialog {
        fun current() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
            ?.window?.decorView?.let(::labels).orEmpty()
        await { current().any { it.text == title } }
        return ShadowDialog.getLatestDialog()
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 40_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for the consented observation", condition())
    }

    @Implements(AccessibilityService::class)
    class ServiceConnection : ShadowAccessibilityService() {
        private var info = AccessibilityServiceInfo()
        var afterBack: (() -> Unit)? = null
        var windowQueries = 0

        @Implementation
        override fun performGlobalAction(action: Int): Boolean {
            val accepted = super.performGlobalAction(action)
            if (accepted && action == AccessibilityService.GLOBAL_ACTION_BACK) {
                // Deliver the window event on the next main loop turn, inside the stability delay.
                Handler(Looper.getMainLooper()).post { afterBack?.invoke() }
            }
            return accepted
        }

        @Implementation
        fun getServiceInfo(): AccessibilityServiceInfo = info

        @Implementation
        fun setServiceInfo(value: AccessibilityServiceInfo) { info = value }

        @Implementation
        override fun getWindowsOnAllDisplays(): SparseArray<List<AccessibilityWindowInfo>> {
            windowQueries++
            val windows = super.getWindowsOnAllDisplays()
            return SparseArray<List<AccessibilityWindowInfo>>(windows.size()).apply {
                for (index in 0 until windows.size()) {
                    put(windows.keyAt(index), windows.valueAt(index).map(AccessibilityWindowInfo::obtain))
                }
            }
        }
    }
}
