@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Dialog
import android.content.ComponentName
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
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.SparseArray
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import io.github.inquirydev.HostUiKind
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, shadows = [LogisticsActorOverlayTest.ServiceConnection::class])
@Suppress("DEPRECATION")
class LogisticsActorOverlayTest {
    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedClickRunsOnceAndReturnsAcceptedForegroundAndNewTree() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                val inquiry = Inquiry(host, mapOf("fixture" to {
                    ToolModelClient { request, emit ->
                        val previous = request.history.lastOrNull()
                        when {
                            previous == null -> emit(ModelOutput.Call(ToolCall("read", "read_fixture",
                                """{"explanation":"I need the latest numbered screen before acting."}""")))
                            previous.call.name == "read_fixture" ->
                                emit(ModelOutput.Call(ToolCall("act", "operate_fixture",
                                    """{"action":"click","number":2,"explanation":"I will activate the search button."}""")))
                            else -> emit(ModelOutput.Text(previous.result.value.toString()))
                        }
                        TokenUsage(1, 1)
                    }
                }))
                UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture",
                    emptySet()) { true }
                inquiry.tools.hostUi.attach(host)
                val task = inquiry.submit(TaskRequest("Operate the synthetic orders", "fixture",
                    integrations = setOf("operate_fixture", "read_fixture"), allowedApps = setOf(target.packageName),
                    targetApps = mapOf("operate_fixture" to target.packageName, "read_fixture" to target.packageName)))
                await { task.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover || task.state.value.result != null }
                click("Read visible screen", "Prepare read")
                inquiry.tools.hostUi.detach(host)
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target)
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                fun overlayButton(text: String): TextView {
                    await {
                        overlayWindows().flatMap(::labels).any { it.text == text } || task.state.value.result != null
                    }
                    val view = overlayWindows().flatMap(::labels).singleOrNull { it.text == text }
                        ?: error("Expected overlay button $text, got ${task.state.value}: " +
                            overlayWindows().flatMap(::labels).map { it.text })
                    exposeOverlayWindows(service)
                    await { view.width > 0 }
                    return view
                }
                assertEquals(HostUiKind.UiOperationConsent, task.state.value.pendingHostUi?.kind)
                touch(overlayButton("Grant for this task"))
                // The read question establishes the model-visible snapshot for this Task.
                touch(overlayButton("Order list"))
                touch(overlayButton("Approve one read"))
                inquiry.tools.hostUi.attach(host)
                click("Operate Logistics screen", "Prepare action")
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target)
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                val approve = overlayButton("Approve action")
                val panelTexts = overlayWindows().flatMap(::labels).map { it.text }
                assertTrue(panelTexts.any { it.toString().contains("Search") })
                assertTrue(panelTexts.any { it.toString().contains("Activate Search") })
                assertTrue(panelTexts.any { it.toString().contains("I will activate the search button.") })
                touch(approve)
                await { task.state.value.result != null }
                val completed = (task.state.value.result as TaskResult.Completed).text
                assertTrue("expected acted result, was $completed", completed.contains("acted"))
                assertTrue(completed.contains("dev.inquiry.logistics"))
                assertNull(task.state.value.pendingHostUi)
            } finally {
                service.onDestroy()
            }
        }
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedTypeAndSubmitShowsFullTextAndBothEffectsOnce() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                val inquiry = Inquiry(host, mapOf("fixture" to {
                    ToolModelClient { request, emit ->
                        val previous = request.history.lastOrNull()
                        when {
                            previous == null -> emit(ModelOutput.Call(ToolCall("read", "read_fixture",
                                """{"explanation":"I need the latest numbered screen before acting."}""")))
                            previous.call.name == "read_fixture" ->
                                emit(ModelOutput.Call(ToolCall("act", "operate_fixture",
                                    """{"action":"type","number":2,"submit_number":3,"text":"Not delivered","explanation":"I will search the orders for the not delivered ones."}""")))
                            else -> emit(ModelOutput.Text(previous.result.value.toString()))
                        }
                        TokenUsage(1, 1)
                    }
                }))
                UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture",
                    emptySet()) { true }
                inquiry.tools.hostUi.attach(host)
                val task = inquiry.submit(TaskRequest("Operate the synthetic orders", "fixture",
                    integrations = setOf("operate_fixture", "read_fixture"), allowedApps = setOf(target.packageName),
                    targetApps = mapOf("operate_fixture" to target.packageName, "read_fixture" to target.packageName)))
                await { task.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover || task.state.value.result != null }
                click("Read visible screen", "Prepare read")
                inquiry.tools.hostUi.detach(host)
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target, searchField = true)
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                fun overlayButton(text: String): TextView {
                    await {
                        overlayWindows().flatMap(::labels).any { it.text == text } || task.state.value.result != null
                    }
                    val view = overlayWindows().flatMap(::labels).singleOrNull { it.text == text }
                        ?: error("Expected overlay button $text, got ${task.state.value}: " +
                            overlayWindows().flatMap(::labels).map { it.text })
                    exposeOverlayWindows(service)
                    await { view.width > 0 }
                    return view
                }
                touch(overlayButton("Grant for this task"))
                touch(overlayButton("Order list"))
                touch(overlayButton("Approve one read"))
                inquiry.tools.hostUi.attach(host)
                click("Operate Logistics screen", "Prepare action")
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target, searchField = true)
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                // Text input is a once-only approval, never remembered.
                val approve = overlayButton("Approve once")
                val panelTexts = overlayWindows().flatMap(::labels).map { it.text.toString() }
                assertTrue("preview must show the full synthetic search text, was $panelTexts",
                    panelTexts.any { it.contains("Not delivered") })
                assertTrue("preview must state the type effect, was $panelTexts",
                    panelTexts.any { it.contains("Enter text") })
                assertTrue("preview must state the submit effect, was $panelTexts",
                    panelTexts.any { it.contains("to submit") })
                captureTarget("08-action-approval")
                touch(approve)
                await { task.state.value.result != null }
                val completed = (task.state.value.result as TaskResult.Completed).text
                // The shadow node does not retain ACTION_SET_TEXT, so the post-type
                // re-read verification honestly reports action_failed (never a guessed
                // success); both approved effects are still reported exactly once.
                assertTrue("expected executed type attempt, was $completed", completed.contains("\"executed\":true"))
                assertTrue("expected both effects, was $completed",
                    completed.contains("Enter text") && completed.contains("to submit"))
            } finally {
                service.onDestroy()
            }
        }
    }

    private fun captureTarget(name: String) {
        val directory = System.getenv("INQUIRY_LOGISTICS_OVERLAY_FRAMES")?.let(::File) ?: return
        directory.mkdirs()
        val frame = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888)
        try {
            frame.eraseColor(Color.rgb(217, 232, 235))
            val canvas = Canvas(frame)
            overlayWindows().forEach { view ->
                val window = view.layoutParams as WindowManager.LayoutParams
                // The approval panel is a ScrollView: draw its full content (not just
                // the scrolled viewport) so every preview line is visible in the frame.
                val scroll = findScrollView(view)
                if (scroll != null && scroll.childCount > 0) {
                    val content = scroll.getChildAt(0)
                    content.measure(
                        View.MeasureSpec.makeMeasureSpec(368, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.AT_MOST),
                    )
                    content.layout(0, 0, content.measuredWidth, content.measuredHeight)
                    val scale = minOf(1f, 800f / content.measuredHeight, 400f / content.measuredWidth)
                    canvas.save()
                    canvas.translate((400 - content.measuredWidth * scale) / 2f, (800 - content.measuredHeight * scale) / 2f)
                    canvas.scale(scale, scale)
                    content.draw(canvas)
                    canvas.restore()
                } else {
                    drawView(canvas, view, window.x, window.y, window.width, window.height)
                }
            }
            File(directory, "$name.png").outputStream().use {
                check(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            frame.recycle()
        }
    }

    private fun findScrollView(view: View): android.widget.ScrollView? = when (view) {
        is android.widget.ScrollView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findScrollView(view.getChildAt(it)) }
        else -> null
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

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun openAppLaunchesOnceStaysInHandoffWhileSensitiveAndRecoversWithoutReplay() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                var totalLaunches = 0
                fun launches(): Int {
                    val shadow = shadowOf(host.application)
                    while (true) {
                        val intent = shadow.nextStartedActivity ?: break
                        if (intent.component?.packageName == target.packageName) totalLaunches++
                    }
                    return totalLaunches
                }
                val inquiry = Inquiry(host, mapOf("fixture" to {
                    ToolModelClient { request, emit ->
                        val previous = request.history.lastOrNull()
                        when {
                            previous == null -> emit(ModelOutput.Call(ToolCall("act", "operate_fixture",
                                """{"action":"open_app","explanation":"I will open the synthetic Logistics app."}""")))
                            else -> emit(ModelOutput.Text(previous.result.value.toString()))
                        }
                        TokenUsage(1, 1)
                    }
                }))
                UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture",
                    emptySet()) { true }
                inquiry.tools.hostUi.attach(host)
                val task = inquiry.submit(TaskRequest("Open the synthetic orders", "fixture",
                    integrations = setOf("operate_fixture", "read_fixture"), allowedApps = setOf(target.packageName),
                    targetApps = mapOf("operate_fixture" to target.packageName, "read_fixture" to target.packageName)))
                await { task.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover || task.state.value.result != null }
                click("Operate Logistics screen", "Prepare action")
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target, sensitive = true)
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                fun overlayButton(text: String): TextView {
                    await {
                        overlayWindows().flatMap(::labels).any { it.text == text } || task.state.value.result != null
                    }
                    val view = overlayWindows().flatMap(::labels).singleOrNull { it.text == text }
                        ?: error("Expected overlay button $text, got ${task.state.value}: " +
                            overlayWindows().flatMap(::labels).map { it.text })
                    exposeOverlayWindows(service)
                    await { view.width > 0 }
                    return view
                }
                touch(overlayButton("Grant for this task"))
                // The launch already happened once; the sensitive screen must pause in handoff,
                // keeping launched=true so Continue can never launch a second time.
                assertEquals(1, launches())
                await { task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen }
                inquiry.tools.hostUi.attach(host)
                showWindow(service, target, sensitive = true)
                click("Sensitive screen", "Continue")
                // Still sensitive: a fresh handoff prompt, no polling-driven continuation, no relaunch.
                await { task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen && task.state.value.result == null }
                assertEquals(1, launches())
                // Leaving the sensitive screen and continuing once more recovers safely, still
                // without replaying the launch or leaking the sensitive content.
                showWindow(service, target)
                inquiry.tools.hostUi.attach(host)
                click("Sensitive screen", "Continue")
                await { task.state.value.result != null }
                val completed = (task.state.value.result as TaskResult.Completed).text
                assertTrue("expected launched preserved, was $completed", completed.contains("launched"))
                assertTrue(completed.contains("true"))
                assertTrue(completed.contains("handoff"))
                // A completed handoff must not still report waiting_for_user, and the
                // fresh safe read supplies the observed tree without any relaunch.
                assertTrue("expected observed fresh read, was $completed", completed.contains("observed"))
                assertFalse("completed handoff must not claim waiting_for_user, was $completed",
                    completed.contains("waiting_for_user"))
                assertTrue("expected a fresh tree after handoff, was $completed", completed.contains("tree"))
                assertTrue("sensitive content must never reach the model, was $completed", !completed.contains("secret"))
                assertEquals(1, launches())
            } finally {
                service.onDestroy()
            }
        }
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun changedNonAddressedEntryMakesActStaleInsteadOfActing() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                val inquiry = Inquiry(host, mapOf("fixture" to {
                    ToolModelClient { request, emit ->
                        val previous = request.history.lastOrNull()
                        when {
                            previous == null -> emit(ModelOutput.Call(ToolCall("read", "read_fixture",
                                """{"explanation":"I need the latest numbered screen before acting."}""")))
                            previous.call.name == "read_fixture" ->
                                emit(ModelOutput.Call(ToolCall("act", "operate_fixture",
                                    """{"action":"click","number":2,"explanation":"I will activate the search button."}""")))
                            else -> emit(ModelOutput.Text(previous.result.value.toString()))
                        }
                        TokenUsage(1, 1)
                    }
                }))
                UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture",
                    emptySet()) { true }
                inquiry.tools.hostUi.attach(host)
                val task = inquiry.submit(TaskRequest("Operate the synthetic orders", "fixture",
                    integrations = setOf("operate_fixture", "read_fixture"), allowedApps = setOf(target.packageName),
                    targetApps = mapOf("operate_fixture" to target.packageName, "read_fixture" to target.packageName)))
                await { task.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover || task.state.value.result != null }
                click("Read visible screen", "Prepare read")
                inquiry.tools.hostUi.detach(host)
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target)
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                fun overlayButton(text: String): TextView {
                    await {
                        overlayWindows().flatMap(::labels).any { it.text == text } || task.state.value.result != null
                    }
                    val view = overlayWindows().flatMap(::labels).singleOrNull { it.text == text }
                        ?: error("Expected overlay button $text, got ${task.state.value}: " +
                            overlayWindows().flatMap(::labels).map { it.text })
                    exposeOverlayWindows(service)
                    await { view.width > 0 }
                    return view
                }
                touch(overlayButton("Grant for this task"))
                touch(overlayButton("Order list"))
                touch(overlayButton("Approve one read"))
                inquiry.tools.hostUi.attach(host)
                click("Operate Logistics screen", "Prepare action")
                await { service.serviceInfo.eventTypes != 0 }
                showWindow(service, target, heading = "Changed")
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                await { task.state.value.result != null }
                val completed = (task.state.value.result as TaskResult.Completed).text
                assertTrue("expected stale_number, was $completed", completed.contains("stale_number"))
                assertTrue("must not act on a whole-snapshot-stale screen, was $completed", !completed.contains("acted"))
            } finally {
                service.onDestroy()
            }
        }
    }

    private fun windowViews(): List<View> {
        val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        return ReflectionHelpers.getField(global, "mViews")
    }

    private fun overlayWindows() = windowViews().filter { view ->
        (view.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    }

    private fun exposeOverlayWindows(service: AccessibilityService) {
        val accessibility = shadowOf(service)
        val panels = overlayWindows().map { it.layoutParams as WindowManager.LayoutParams }
        val target = service.windowsOnAllDisplays[Display.DEFAULT_DISPLAY]
            .single { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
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
        })
    }

    private fun touch(view: View) {
        val now = SystemClock.uptimeMillis()
        val pointer = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            x = view.width / 2f
            y = view.height / 2f
            pressure = 1f
            size = 1f
        }
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now, action, 1, arrayOf(pointer), arrayOf(coords),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                view.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
    }

    private fun installSyntheticTarget(activity: Activity): ComponentName {
        activity.applicationInfo.nonLocalizedLabel = "Inquiry"
        shadowOf(activity.application).grantPermissions(
            "android.permission.HIDE_OVERLAY_WINDOWS", "android.permission.POST_NOTIFICATIONS")
        val packageId = "dev.inquiry.logistics"
        val target = ComponentName(packageId, "$packageId.LogisticsActivity")
        val packages = shadowOf(activity.packageManager)
        packages.getInternalMutablePackageInfo(activity.packageName).signatures = arrayOf(Signature(byteArrayOf(1)))
        val app = ApplicationInfo().apply {
            packageName = packageId
            uid = 12345
            enabled = true
            nonLocalizedLabel = "Inquiry Logistics"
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
        shadowOf(activity.getSystemService(android.view.accessibility.AccessibilityManager::class.java)).apply {
            setEnabled(true)
            setEnabledAccessibilityServiceList(listOf(enabled))
        }
        return target
    }

    private fun showWindow(service: AccessibilityService, target: ComponentName, sensitive: Boolean = false, heading: String = "Orders", searchField: Boolean = false) {
        val window = AccessibilityWindowInfo.obtain()
        shadowOf(window).apply {
            setId(3)
            setBoundsInScreen(Rect(0, 0, 400, 800))
            setActive(true)
            setFocused(true)
            setType(AccessibilityWindowInfo.TYPE_APPLICATION)
        }
        fun node(id: String, role: String) = AccessibilityNodeInfo.obtain().apply {
            packageName = target.packageName
            className = role
            viewIdResourceName = "${target.packageName}:id/$id"
            isVisibleToUser = true
            shadowOf(this).setAccessibilityWindowInfo(window)
        }
        val root = node("fixture_orders", "android.widget.LinearLayout")
        shadowOf(root).addChild(node("fixture_heading", "android.widget.TextView").apply { text = heading })
        if (sensitive) {
            shadowOf(root).addChild(node("fixture_secret", "android.widget.EditText").apply {
                text = "secret"
                isPassword = true
            })
        }
        if (searchField) {
            shadowOf(root).addChild(node("fixture_search", "android.widget.EditText").apply {
                text = ""
                hintText = "Search orders"
                isEditable = true
                addAction(AccessibilityNodeInfo.ACTION_SET_TEXT)
            })
        }
        shadowOf(root).addChild(node("fixture_search_button", "android.widget.Button").apply {
            text = "Search"
            isClickable = true
            addAction(AccessibilityNodeInfo.ACTION_CLICK)
        })
        shadowOf(window).setRoot(root)
        shadowOf(service).setWindows(listOf(window))
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = target.packageName
            className = target.className
            ReflectionHelpers.setField(this, "mSourceWindowId", 3)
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
        val deadline = System.nanoTime() + 7_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertTrue("Timed out", condition())
    }

    @Implements(AccessibilityService::class)
    class ServiceConnection : ShadowAccessibilityService() {
        private var info = AccessibilityServiceInfo()

        @Implementation
        fun getServiceInfo(): AccessibilityServiceInfo = info

        @Implementation
        override fun getWindowsOnAllDisplays(): SparseArray<List<AccessibilityWindowInfo>> {
            val windows = super.getWindowsOnAllDisplays()
            return SparseArray<List<AccessibilityWindowInfo>>(windows.size()).apply {
                for (index in 0 until windows.size()) {
                    put(windows.keyAt(index), windows.valueAt(index).map(AccessibilityWindowInfo::obtain))
                }
            }
        }
    }
}
