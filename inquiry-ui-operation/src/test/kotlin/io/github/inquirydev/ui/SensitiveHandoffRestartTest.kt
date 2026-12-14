@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Dialog
import android.app.NotificationManager
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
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
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
@Config(sdk = [30], manifest = Config.NONE, shadows = [SensitiveHandoffRestartTest.ServiceConnection::class])
@Suppress("DEPRECATION")
class SensitiveHandoffRestartTest {

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sensitiveHandoffSurvivesProcessRestartWithoutReplayOrSensitiveContent() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                val recordsDir = Files.createTempDirectory("inquiry-sensitive-records").toFile()
                var totalLaunches = 0
                fun launches(): Int {
                    val shadow = shadowOf(host.application)
                    while (true) {
                        val intent = shadow.nextStartedActivity ?: break
                        if (intent.component?.packageName == target.packageName) totalLaunches++
                    }
                    return totalLaunches
                }
                val firstModelCalls = AtomicInteger()
                val explanation = "I will open the synthetic Logistics app."
                val firstInquiry = Inquiry(host, mapOf("fixture" to {
                    ToolModelClient { request, emit ->
                        firstModelCalls.incrementAndGet()
                        val previous = request.history.lastOrNull()
                        if (previous == null) {
                            emit(ModelOutput.Call(ToolCall("act-1", "operate_fixture",
                                """{"action":"open_app","explanation":"$explanation"}""")))
                        } else {
                            emit(ModelOutput.Text(previous.result.value.toString()))
                        }
                        TokenUsage(1, 1)
                    }
                }), recordDirectory = recordsDir)
                UiOperation.install(host, firstInquiry, "read_fixture", target, 0, "operate_fixture",
                    emptySet()) { true }
                firstInquiry.tools.hostUi.attach(host)
                val task = firstInquiry.submit(TaskRequest("Open the synthetic orders", "fixture",
                    integrations = setOf("operate_fixture", "read_fixture"), allowedApps = setOf(target.packageName),
                    targetApps = mapOf("operate_fixture" to target.packageName, "read_fixture" to target.packageName)))
                await { task.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover || task.state.value.result != null }
                click("Operate Logistics screen", "Prepare action")
                await { service.serviceInfo.eventTypes != 0 }
                firstInquiry.tools.hostUi.detach(host)
                showWindow(service, target, sensitive = true)
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                touch(overlayButton("Grant for this task"))
                assertEquals(1, launches())
                await { task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen }
                assertNull(task.state.value.result)

                // Persisted storage before the simulated kill: only the waiting state,
                // the classification category and the target app -- never the sensitive
                // field value, the model's parameters or its explanation.
                val savedText = recordsDir.resolve("${task.id}.json").readText()
                assertTrue("category must be retained, was $savedText", savedText.contains("protected_input"))
                assertTrue("target app must be retained, was $savedText", savedText.contains(target.packageName))
                assertFalse("sensitive field value must not persist", savedText.contains("secret"))
                assertFalse("pending parameters must not persist", savedText.contains(explanation))
                assertFalse("pending parameters must not persist", savedText.contains("open_app"))

                // Overlay/Host unavailable: the SDK returns via a notification.
                val notificationManager = host.getSystemService(NotificationManager::class.java)
                await { notificationManager.activeNotifications.isNotEmpty() }
                val notice = notificationManager.activeNotifications.single().notification
                assertTrue(notice.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString()
                    .startsWith("Return to"))

                // --- Simulated Host process restart: fresh Inquiry over a copy of the
                // saved records (the first execution stays suspended in this JVM and can
                // never be continued through the new instance). ---
                val restartedDir = Files.createTempDirectory("inquiry-sensitive-restarted").toFile()
                recordsDir.copyRecursively(restartedDir, overwrite = true)
                // The copied records are now the only surviving state (as after process
                // death); stopping the first instance must not rewrite the copy.
                runBlockingSdk { firstInquiry.cancel(task.id) }
                runBlockingSdk { task.awaitResult() }
                val secondModelCalls = AtomicInteger()
                val secondHistories = mutableListOf<String>()
                val secondInquiry = Inquiry(host, mapOf("fixture" to {
                    ToolModelClient { request, emit ->
                        secondModelCalls.incrementAndGet()
                        secondHistories += request.history.toString()
                        val previous = request.history.lastOrNull()
                        emit(ModelOutput.Text(previous?.result?.value.toString()))
                        TokenUsage(1, 1)
                    }
                }), recordDirectory = restartedDir)
                UiOperation.install(host, secondInquiry, "read_fixture", target, 0, "operate_fixture",
                    emptySet()) { true }

                // Reconnect by Task ID only: no automatic observation, polling or resumption.
                val reconnected = requireNotNull(runBlockingSdk { secondInquiry.get(task.id) })
                assertTrue(reconnected.state.value.isInterrupted)
                assertNull(reconnected.state.value.result)
                assertEquals(HostUiKind.SensitiveScreen, reconnected.state.value.pendingHostUi?.kind)
                assertEquals(0, secondModelCalls.get())
                assertEquals(1, launches())

                val resumed = requireNotNull(runBlockingSdk { secondInquiry.resume(task.id) })
                await {
                    resumed.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen ||
                        resumed.state.value.result != null
                }
                // Resume re-enters the handoff wait; the model is not called and the
                // launch is not replayed while the User has not pressed Continue.
                assertEquals(0, secondModelCalls.get())
                assertEquals(1, launches())
                assertNull(resumed.state.value.result)

                // Continue while still sensitive: remain in handoff, still no model
                // call, no observation release and no relaunch.
                val firstRequestId = resumed.state.value.pendingHostUi?.id
                secondInquiry.tools.hostUi.attach(host)
                showWindow(service, target, sensitive = true)
                click("Sensitive screen", "Continue")
                await {
                    val pending = resumed.state.value.pendingHostUi
                    pending?.kind == HostUiKind.SensitiveScreen && pending.id != firstRequestId &&
                        resumed.state.value.result == null
                }
                assertEquals(0, secondModelCalls.get())
                assertEquals(1, launches())

                // The User leaves the sensitive screen and continues: verification
                // passes and the Task continues from the fresh screen with the launch
                // reported honestly -- no tree, no replay, no sensitive content.
                secondInquiry.tools.hostUi.attach(host)
                showWindow(service, target, sensitive = false)
                click("Sensitive screen", "Continue")
                await { resumed.state.value.result != null }
                val completed = (resumed.state.value.result as TaskResult.Completed).text
                assertTrue("expected launched, was $completed", completed.contains("\"status\":\"launched\""))
                assertTrue("expected handoff completed, was $completed", completed.contains("\"handoff\":\"completed\""))
                assertTrue("expected null tree, was $completed", completed.contains("\"tree\":null"))
                assertFalse("sensitive content must never reach the model", completed.contains("secret"))
                assertEquals(1, launches())

                // Model input after restart carries no field values, trigger words,
                // original parameters, trees or explanation for the pending action.
                val history = secondHistories.joinToString("\n")
                assertFalse("model history leaked the field value: $history", history.contains("secret"))
                assertFalse("model history leaked parameters: $history", history.contains(explanation))
                assertFalse("model history leaked parameters: $history", history.contains("open_app"))
                val savedAfter = restartedDir.resolve("${task.id}.json").readText()
                assertFalse("persisted history leaked the field value", savedAfter.contains("secret"))
                assertFalse("persisted history leaked parameters", savedAfter.contains(explanation))
            } finally {
                service.onDestroy()
            }
        }
    }

    private fun <T> runBlockingSdk(block: suspend () -> T): T =
        kotlinx.coroutines.runBlocking { block() }

    private fun overlayButton(text: String): TextView {
        await { overlayWindows().flatMap(::labels).any { it.text == text } }
        val view = overlayWindows().flatMap(::labels).singleOrNull { it.text == text }
            ?: error("Expected overlay button $text, got ${overlayWindows().flatMap(::labels).map { it.text }}")
        exposeOverlayWindows(currentService())
        await { view.width > 0 }
        return view
    }

    private var serviceRef: AccessibilityService? = null

    private fun currentService(): AccessibilityService = checkNotNull(serviceRef)

    private fun windowViews(): List<View> {
        val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        return ReflectionHelpers.getField(global, "mViews")
    }

    private fun overlayWindows() = windowViews().filter { view ->
        (view.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    }

    private fun exposeOverlayWindows(service: AccessibilityService) {
        serviceRef = service
        val accessibility = shadowOf(service)
        val panels = overlayWindows().map { it.layoutParams as WindowManager.LayoutParams }
        val targetWindow = service.windowsOnAllDisplays[Display.DEFAULT_DISPLAY]
            .single { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        accessibility.setWindows(listOf(targetWindow) + panels.mapIndexed { index, params ->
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
            packageName = target.packageName
            name = target.className
            applicationInfo = app
            enabled = true
            exported = true
        })
        val svc = ServiceInfo().apply {
            packageName = activity.packageName
            name = ScreenObservationService::class.java.name
            permission = Manifest.permission.BIND_ACCESSIBILITY_SERVICE
            metaData = Bundle().apply { putString("io.github.inquirydev.ui.distribution", "NON_PLAY") }
        }
        packages.addOrUpdateService(svc)
        val enabled = AccessibilityServiceInfo()
        ReflectionHelpers.setField(enabled, "mResolveInfo", ResolveInfo().apply { serviceInfo = svc })
        shadowOf(activity.getSystemService(android.view.accessibility.AccessibilityManager::class.java)).apply {
            setEnabled(true)
            setEnabledAccessibilityServiceList(listOf(enabled))
        }
        return target
    }

    private fun showWindow(
        service: AccessibilityService,
        target: ComponentName,
        sensitive: Boolean = false,
    ) {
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
        shadowOf(root).addChild(node("fixture_heading", "android.widget.TextView").apply { text = "Orders" })
        if (sensitive) {
            shadowOf(root).addChild(node("fixture_secret", "android.widget.EditText").apply {
                text = "secret"
                isPassword = true
            })
        }
        val searchButton = node("fixture_search_button", "android.widget.Button").apply {
            text = "Search"
            isClickable = true
            addAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        shadowOf(root).addChild(searchButton)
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

    private fun latestDialogLabels(): List<CharSequence> =
        ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
            ?.window?.decorView?.let(::labels)?.map { it.text } ?: emptyList()

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 7_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertTrue("Timed out; latest dialog labels=${latestDialogLabels()}", condition())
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
