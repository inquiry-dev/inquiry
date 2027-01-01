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
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.Display
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
    fun operationRequiresAnExplicitBooleanBeforeScreenTakeover() = withActor { host, target ->
        var schema = ""
        val inquiry = Inquiry(host, mapOf("fixture" to {
            ToolModelClient { request, emit ->
                if (request.history.isEmpty()) {
                    schema = request.tools.single { it.name == "operate_fixture" }.schema
                    emit(ModelOutput.Call(ToolCall("act", "operate_fixture", request.instruction)))
                } else {
                    emit(ModelOutput.Text(request.history.single().result.value.toString()))
                }
                TokenUsage(1, 1)
            }
        }))
        UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture", emptySet()) { true }
        inquiry.tools.hostUi.attach(host)
        for (flag in listOf(null, "null", "1", "\"false\"", "\"true\"", "{}", "[]")) {
            val field = flag?.let { ""","consequential":$it""" }.orEmpty()
            val arguments = """{"action":"back"$field}"""
            val task = inquiry.submit(TaskRequest(arguments, "fixture",
                integrations = setOf("operate_fixture"), allowedApps = setOf(target.packageName),
                targetApps = mapOf("operate_fixture" to target.packageName)))
            await { task.state.value.pendingHostUi != null || task.state.value.result != null }
            assertNull(arguments, task.state.value.pendingHostUi)
            assertEquals(arguments, """{"status":"invalid_arguments"}""",
                (task.state.value.result as TaskResult.Completed).text)
        }
        val contract = Json.parseToJsonElement(schema).jsonObject
        assertTrue(JsonPrimitive("consequential") in contract.getValue("required").jsonArray)
        assertEquals(JsonPrimitive("boolean"),
            contract.getValue("properties").jsonObject.getValue("consequential").jsonObject["type"])
    }

    @Test
    fun modelOnlySeesInScopeAvailableOperationsAndDispatchRechecksTrust() = withActor { host, target ->
        val trusted = AtomicBoolean(true)
        val operation = "operate_fixture"
        var offered = emptySet<String>()
        val inquiry = Inquiry(host, mapOf("fixture" to {
            ToolModelClient { request, emit ->
                if (request.history.isEmpty()) {
                    offered = request.tools.map { it.name }.toSet().intersect(setOf(operation, "read_fixture"))
                    // Lose trust between tool discovery and dispatch, even for a valid request.
                    trusted.set(false)
                    emit(ModelOutput.Call(ToolCall("act", operation,
                        """{"action":"back","consequential":false}""")))
                } else {
                    emit(ModelOutput.Text(request.history.single().result.error ?: "Unexpected operation"))
                }
                TokenUsage(1, 1)
            }
        }))
        UiOperation.install(host, inquiry, "read_fixture", target, 0, operation, emptySet(), trusted::get)
        val scoped = TaskRequest("Operate the synthetic orders", "fixture",
            integrations = setOf(operation), allowedApps = setOf(target.packageName),
            targetApps = mapOf(operation to target.packageName))
        fun attempt(request: TaskRequest, available: Boolean = true, visible: Boolean = false) {
            trusted.set(available)
            val task = inquiry.submit(request)
            await { task.state.value.pendingHostUi != null || task.state.value.result != null }
            assertNull(task.state.value.pendingHostUi)
            assertEquals(request.toString(), if (visible) setOf(operation) else emptySet(), offered)
            val expected = if (operation in request.disabledHostTools) "Tool disabled" else "Tool not found"
            assertEquals(expected, (task.state.value.result as TaskResult.Completed).text)
        }
        attempt(scoped, available = false)
        attempt(scoped.copy(disabledHostTools = setOf(operation)))
        attempt(scoped.copy(integrations = null))
        attempt(scoped.copy(integrations = setOf("read_fixture")))
        attempt(scoped.copy(allowedApps = null))
        attempt(scoped.copy(allowedApps = emptySet()))
        attempt(scoped.copy(targetApps = emptyMap()))
        attempt(scoped.copy(targetApps = mapOf(operation to "other.app")))
        attempt(scoped, visible = true)
    }

    private fun withActor(block: (Activity, ComponentName) -> Unit) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                block(host, target)
            } finally {
                service.onDestroy()
            }
        }
    }

    // The order below is what an API 36 emulator delivers: the Home app or Recents, the Target
    // App's starting window, its activity event, and only then a listed, focused, still window.

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun startingWindowOfTheTargetBeforeItsActivityDoesNotStopTheRead() = awaitingRead {
        stateEvent(target.packageName, "android.widget.FrameLayout", 2)
        assertStillWaiting()
        showWindow(service, target)
        assertGrantPanel()
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun startingWindowOfTheTargetAfterItsActivityDoesNotStopTheRead() = awaitingRead {
        listWindows(applicationWindow(3, focused = false))
        stateEvent(target.packageName, target.className, 3)
        pass(200)
        stateEvent(target.packageName, "android.widget.FrameLayout", 2)
        assertStillWaiting()
        showWindow(service, target)
        assertGrantPanel()
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun targetDialogThatKeepsFocusWhileTheTargetSettlesEndsPaused() = awaitingRead {
        listWindows(applicationWindow(3, focused = false), applicationWindow(4, focused = true))
        stateEvent(target.packageName, target.className, 3)
        stateEvent(target.packageName, "android.app.AlertDialog", 4)
        windowsChanged()
        pass(12_000)
        assertPaused("unexpected_window")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun targetListedAndFocusedAfterItsArrivalEventGetsTheOverlay() = awaitingRead {
        listWindows()
        stateEvent(target.packageName, target.className, 3)
        windowsChanged()
        pass(300)
        assertStillWaiting()
        listWindows(applicationWindow(3, focused = false))
        windowsChanged()
        pass(300)
        assertStillWaiting()
        showWindow(service, target)
        assertGrantPanel()
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun overlayIsPlacedOnlyAfterTheArrivingWindowStopsMoving() = awaitingRead {
        showWindow(service, target)
        val window = service.windowsOnAllDisplays[Display.DEFAULT_DISPLAY].single()
        shadowOf(window).setBoundsInScreen(Rect(0, 53, 400, 853))
        listWindows(window)
        windowsChanged()
        pass(150)
        shadowOf(window).setBoundsInScreen(Rect(0, 0, 400, 800))
        listWindows(window)
        windowsChanged()
        assertGrantPanel()
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun passingThroughHomeAndRecentsBeforeArrivalDoesNotStopTheRead() = awaitingRead {
        stateEvent(HOME_PACKAGE, "$HOME_PACKAGE.Launcher", 7)
        assertStillWaiting()
        stateEvent("com.android.systemui", "android.widget.FrameLayout", 8)
        assertStillWaiting()
        showWindow(service, target)
        assertGrantPanel()
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anotherAppAfterHomeAndBeforeArrivalStopsTheRead() = awaitingRead {
        stateEvent(HOME_PACKAGE, "$HOME_PACKAGE.Launcher", 7)
        assertStillWaiting()
        stateEvent("com.example.other", "com.example.other.Main", 9)
        assertPaused("unexpected_window")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anotherAppWhileTheTargetSettlesStopsTheRead() = awaitingRead {
        listWindows()
        stateEvent(target.packageName, target.className, 3)
        pass(200)
        assertStillWaiting()
        stateEvent("com.example.other", "com.example.other.Main", 9)
        assertPaused("unexpected_window")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun goingHomeWhileTheTargetSettlesStopsTheRead() = awaitingRead {
        listWindows()
        stateEvent(target.packageName, target.className, 3)
        pass(200)
        assertStillWaiting()
        stateEvent(HOME_PACKAGE, "$HOME_PACKAGE.Launcher", 7)
        assertPaused("unexpected_window")
    }

    // Recents on Android 11 announces itself again when its closing animation ends.
    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun recentsAnnouncedLateWhileTheTargetIsInFrontDoesNotStopTheRead() = awaitingRead {
        showWindow(service, target)
        pass(200)
        assertStillWaiting()
        stateEvent(HOME_PACKAGE, "$HOME_PACKAGE.Launcher", 7)
        assertGrantPanel()
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun goingHomeStopsTheReadEvenIfTheTargetIsStillListedWhenHomeIsAnnounced() = awaitingRead {
        showWindow(service, target)
        pass(200)
        assertStillWaiting()
        stateEvent(HOME_PACKAGE, "$HOME_PACKAGE.Launcher", 7)
        listWindows()
        windowsChanged()
        pass(100)
        assertPaused("unexpected_window")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homeAnnouncedLastWhileTheTargetSettlesMakesItSettleAgain() = awaitingRead {
        showWindow(service, target)
        pass(400)
        stateEvent(HOME_PACKAGE, "$HOME_PACKAGE.Launcher", 7)
        pass(200)
        assertTrue("no panel before the target has settled again", overlayWindows().isEmpty())
        assertGrantPanel()
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun targetThatNeverGetsFocusTimesOutPaused() = awaitingRead {
        stateEvent(target.packageName, target.className, 3)
        listWindows(applicationWindow(3, focused = false))
        windowsChanged()
        pass(1_000)
        assertStillWaiting()
        pass(6_000)
        assertPaused("unexpected_window")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun protectedWindowWhileTheTargetSettlesStopsTheRead() = awaitingRead {
        listWindows()
        stateEvent(target.packageName, target.className, 3)
        pass(200)
        assertStillWaiting()
        val system = applicationWindow(50, focused = true)
        shadowOf(system).setType(AccessibilityWindowInfo.TYPE_SYSTEM)
        shadowOf(system).setLayer(50)
        listWindows(applicationWindow(3, focused = false), system)
        windowsChanged()
        assertPaused("protected_window", HostUiKind.SensitiveScreen)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun announcementOfAnOverlayWindowThatIsNotListedYetDoesNotStopTheRead() = awaitingRead {
        showWindow(service, target)
        await { overlayWindows().isNotEmpty() }
        stateEvent(host.packageName, "android.view.View", 90)
        assertGrantPanel()
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun panelListedSecondsAfterItIsAddedStillShowsTheGrant() = awaitingRead {
        showWindow(service, target)
        await { overlayWindows().isNotEmpty() }
        pass(3_000)
        assertGrantPanel()
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun panelThatIsNeverListedEndsPaused() = awaitingRead {
        showWindow(service, target)
        await { overlayWindows().isNotEmpty() }
        pass(12_000)
        assertPaused("overlay_unavailable")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun targetThatMovesBeforeThePanelIsListedGetsTheOverlayWhereItStops() = awaitingRead {
        showWindow(service, target)
        val window = service.windowsOnAllDisplays[Display.DEFAULT_DISPLAY].single()
        shadowOf(window).setBoundsInScreen(Rect(0, 53, 400, 853))
        listWindows(window)
        windowsChanged()
        await { overlayWindows().isNotEmpty() }
        shadowOf(window).setBoundsInScreen(Rect(0, 0, 400, 800))
        listWindows(window)
        windowsChanged()
        pass(2_000)
        assertGrantPanel()
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun targetThatMovesUnderTheListedPanelEndsPaused() = awaitingRead {
        showWindow(service, target)
        assertGrantPanel()
        val windows = service.windowsOnAllDisplays[Display.DEFAULT_DISPLAY]
        shadowOf(windows.single { it.id == 3 }).setBoundsInScreen(Rect(0, 53, 400, 853))
        listWindows(*windows.toTypedArray())
        windowsChanged()
        assertPaused("unexpected_window")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun hostScreenTakingOverTheOverlayStillStopsTheRead() = awaitingRead {
        showWindow(service, target)
        assertGrantPanel()
        stateEvent(host.packageName, host.javaClass.name, 91)
        assertPaused("unexpected_window")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun continueAfterALaunchPausedBeforeAnyGrantReportsOnlyTheLaunch() =
        awaitingAction("open_app") {
            stateEvent("com.example.other", "com.example.other.Main", 9)
            assertPaused("unexpected_window")
            inquiry.tools.hostUi.attach(host)
            click("Screen reading paused", "Continue")
            await { task.state.value.result != null }
            val completed = (task.state.value.result as TaskResult.Completed).text
            assertTrue(completed, completed.contains("\"status\":\"launched\""))
            assertTrue(completed, completed.contains("\"tree\":null"))
            assertTrue(completed, completed.contains("\"foreground\":\"unknown\""))
            assertTrue(overlayWindows().isEmpty())
            var launches = 0
            while (true) {
                val intent = shadowOf(host.application).nextStartedActivity ?: break
                if (intent.component == target) launches++
            }
            assertEquals(1, launches)
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun continueAfterAPauseBeforeAnyGrantAsksAgainForAnActionThatNeverRan() =
        awaitingAction("back") {
            stateEvent("com.example.other", "com.example.other.Main", 9)
            assertPaused("unexpected_window")
            inquiry.tools.hostUi.attach(host)
            click("Screen reading paused", "Continue")
            await {
                task.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover || task.state.value.result != null
            }
            assertNull(task.state.value.result)
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun revokedGrantStaysTerminalOnContinue() = awaitingAction("open_app") {
        showWindow(service, target)
        assertGrantPanel()
        touch(overlayWindows().flatMap(::labels).single { it.text == "Grant for this task" })
        await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
        exposeOverlayWindows(service)
        touch(overlayWindows().flatMap(::labels).single { it.text == "Stop & pause" })
        assertPaused("ui_operation_paused")
        kotlinx.coroutines.runBlocking {
            inquiry.authorizations.list().forEach { assertTrue(inquiry.authorizations.revoke(it.id)) }
        }
        inquiry.tools.hostUi.attach(host)
        click("Screen reading paused", "Continue")
        await { task.state.value.result != null }
        val completed = (task.state.value.result as TaskResult.Completed).text
        assertEquals("""{"status":"unavailable"}""", completed)
    }

    // On a device the Host App is in front when the User taps Continue. The Target App's
    // window is listed only after the User has switched to it.

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun continueWaitsForTheUserToReachTheTargetThenAsksThemBack() = awaitingAction("open_app") {
        pauseUnderAGrant()
        continueFromTheHost()
        assertStillWaiting()
        stateEvent(HOME_PACKAGE, "$HOME_PACKAGE.Launcher", 7)
        assertStillWaiting()
        showWindow(service, target)
        await { notifications().isNotEmpty() || task.state.value.result != null }
        assertNull("the User is still in Logistics", task.state.value.result)
        assertTrue(notifications().single().notification.extras
            .getCharSequence(android.app.Notification.EXTRA_TITLE).toString().startsWith("Return to"))
        assertTrue(overlayWindows().isEmpty())
        inquiry.tools.hostUi.attach(host)
        await { task.state.value.result != null }
        val completed = (task.state.value.result as TaskResult.Completed).text
        assertTrue(completed, completed.contains("\"status\":\"launched\""))
        assertTrue(completed, completed.contains("\"tree\":null"))
        assertTrue(notifications().isEmpty())
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun continueWithoutArrivalAsksAgainAfterThirtySeconds() = awaitingAction("open_app") {
        pauseUnderAGrant()
        val first = continueFromTheHost()
        assertStillWaiting()
        pass(25_000)
        assertStillWaiting()
        pass(6_000)
        assertAskedAgain(first, "ui_operation_paused")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anotherAppAfterContinueAsksAgain() = awaitingAction("open_app") {
        pauseUnderAGrant()
        val first = continueFromTheHost()
        assertStillWaiting()
        stateEvent("com.example.other", "com.example.other.Main", 9)
        assertAskedAgain(first, "ui_operation_paused")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homeAnnouncedAfterTheTargetSettledOnContinueAsksAgain() = awaitingAction("open_app") {
        pauseUnderAGrant()
        val first = continueFromTheHost()
        assertStillWaiting()
        onTrustCheck = {
            onTrustCheck = null
            stateEvent(HOME_PACKAGE, "$HOME_PACKAGE.Launcher", 7)
        }
        showWindow(service, target)
        assertAskedAgain(first, "ui_operation_paused")
        assertNull("the trust check ran", onTrustCheck)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun grantRevokedWhileContinueWaitsIsTerminal() = awaitingAction("open_app") {
        pauseUnderAGrant()
        continueFromTheHost()
        assertStillWaiting()
        kotlinx.coroutines.runBlocking {
            inquiry.authorizations.list().forEach { assertTrue(inquiry.authorizations.revoke(it.id)) }
        }
        showWindow(service, target)
        await { task.state.value.result != null }
        assertEquals("""{"status":"unavailable"}""", (task.state.value.result as TaskResult.Completed).text)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [ConsentedObservationTest.CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun grantRevokedWhileContinueSettlesIsTerminalWithoutReading() = awaitingAction("open_app") {
        pauseUnderAGrant()
        continueFromTheHost()
        assertStillWaiting()
        // Arrived: Android has announced the window but has not listed it yet.
        stateEvent(target.packageName, target.className, 3)
        pass(200)
        kotlinx.coroutines.runBlocking {
            inquiry.authorizations.list().forEach { assertTrue(inquiry.authorizations.revoke(it.id)) }
        }
        ConsentedObservationTest.CountingWindow.reads = 0
        showWindow(service, target)
        await { task.state.value.result != null }
        assertEquals("""{"status":"unavailable"}""", (task.state.value.result as TaskResult.Completed).text)
        assertEquals(0, ConsentedObservationTest.CountingWindow.reads)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cancelWhileContinueWaitsEndsTheWait() = awaitingAction("open_app") {
        pauseUnderAGrant()
        continueFromTheHost()
        assertStillWaiting()
        val cancelled = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            .async { inquiry.cancel(task.id) }
        await { cancelled.isCompleted && task.state.value.result != null }
        assertEquals(TaskResult.Cancelled, task.state.value.result)
        assertEquals(0, service.serviceInfo.eventTypes)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homeWithoutABackStillPauses() = awaitingAction("back") {
        showWindow(service, target)
        assertGrantPanel()
        stateEvent(HOME_PACKAGE, "$HOME_PACKAGE.Launcher", 7)
        assertPaused("unexpected_window")
    }

    private fun Waiting.pauseUnderAGrant() {
        showWindow(service, target)
        assertGrantPanel()
        touch(overlayWindows().flatMap(::labels).single { it.text == "Grant for this task" })
        await { overlayWindows().flatMap(::labels).any { it.text == "Approve action" } }
        exposeOverlayWindows(service)
        touch(overlayWindows().flatMap(::labels).single { it.text == "Stop & pause" })
        assertPaused("ui_operation_paused")
        listWindows()
    }

    /** Taps Continue with the Host App in front, then lets the User leave it. */
    private fun Waiting.continueFromTheHost(): String {
        val prompt = checkNotNull(task.state.value.pendingHostUi).id
        inquiry.tools.hostUi.attach(host)
        click("Screen reading paused", "Continue")
        inquiry.tools.hostUi.detach(host)
        // The wait starts after background work. Time that passes before it counts for nothing.
        await { task.state.value.pendingHostUi?.kind == HostUiKind.UiOperationConsent }
        return prompt
    }

    private fun Waiting.assertAskedAgain(previous: String, category: String) {
        await {
            task.state.value.result != null || task.state.value.pendingHostUi?.let {
                it.kind == HostUiKind.UiOperationPaused && it.id != previous
            } == true
        }
        assertEquals(category, task.state.value.pendingHostUi?.category)
        assertNull(task.state.value.result)
    }

    private fun Waiting.notifications() =
        host.getSystemService(android.app.NotificationManager::class.java).activeNotifications.toList()

    // A pause voids every screen number, so a numbered action cannot be previewed again.
    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun continueAfterAPausedNumberedActionAsksForAFreshReadInstead() = awaiting(
        ToolCall("act", "operate_fixture", """{"action":"click","number":2,"consequential":false}"""),
        "Operate Logistics screen", "Prepare action",
    ) {
        stateEvent("com.example.other", "com.example.other.Main", 9)
        assertPaused("unexpected_window")
        inquiry.tools.hostUi.attach(host)
        click("Screen reading paused", "Continue")
        await {
            task.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover || task.state.value.result != null
        }
        val completed = (task.state.value.result as? TaskResult.Completed)?.text.orEmpty()
        assertTrue("expected handoff_completed, got ${task.state.value}", completed.contains("\"status\":\"handoff_completed\""))
        assertTrue(completed, completed.contains("\"executed\":false"))
        assertTrue(completed, completed.contains("\"tree\":null"))
    }

    private class Waiting(
        val host: Activity,
        val target: ComponentName,
        val service: ScreenObservationService,
        val inquiry: Inquiry,
        val task: io.github.inquirydev.TaskHandle,
    )

    private fun awaitingRead(block: Waiting.() -> Unit) = awaiting(
        ToolCall("read", "read_fixture", "{}"), "Read visible screen", "Prepare read", block)

    private fun awaitingAction(action: String, block: Waiting.() -> Unit) = awaiting(
        ToolCall("act", "operate_fixture", """{"action":"$action","consequential":false}"""),
        "Operate Logistics screen", "Prepare action", block)

    private var onTrustCheck: (() -> Unit)? = null

    private fun awaiting(call: ToolCall, title: String, button: String, block: Waiting.() -> Unit) =
        withActor { host, target ->
            shadowOf(host.packageManager).addResolveInfoForIntent(
                android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_HOME),
                ResolveInfo().apply {
                    activityInfo = ActivityInfo().apply {
                        packageName = HOME_PACKAGE
                        name = "$HOME_PACKAGE.Launcher"
                        applicationInfo = ApplicationInfo().apply {
                            packageName = HOME_PACKAGE
                            flags = ApplicationInfo.FLAG_SYSTEM
                        }
                    }
                },
            )
            val service = checkNotNull(ScreenObservationService.connected)
            val inquiry = Inquiry(host, mapOf("fixture" to {
                ToolModelClient { request, emit ->
                    if (request.history.isEmpty()) emit(ModelOutput.Call(call))
                    else emit(ModelOutput.Text(request.history.last().result.value.toString()))
                    TokenUsage(1, 1)
                }
            }))
            UiOperation.install(host, inquiry, "read_fixture", target, 0, "operate_fixture", emptySet()) {
                onTrustCheck?.invoke()
                true
            }
            inquiry.tools.hostUi.attach(host)
            val task = inquiry.submit(TaskRequest("Operate the synthetic orders", "fixture",
                integrations = setOf("operate_fixture", "read_fixture"), allowedApps = setOf(target.packageName),
                targetApps = mapOf("operate_fixture" to target.packageName, "read_fixture" to target.packageName)))
            await { task.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover || task.state.value.result != null }
            click(title, button)
            inquiry.tools.hostUi.detach(host)
            await { service.serviceInfo.eventTypes != 0 }
            try {
                Waiting(host, target, service, inquiry, task).block()
            } finally {
                // A failed assertion must not leave a suspended Task behind for the next test.
                val cancelled = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
                    .async { inquiry.cancel(task.id) }
                await { cancelled.isCompleted }
                // Let the cancelled wait unwind and drain the overlay's own timers on this looper.
                pass(35_000)
            }
        }

    private fun Waiting.stateEvent(source: String, type: String, window: Int) {
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = source
            className = type
            ReflectionHelpers.setField(this, "mSourceWindowId", window)
        })
    }

    private fun Waiting.windowsChanged() {
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))
    }

    private fun Waiting.listWindows(vararg windows: AccessibilityWindowInfo) {
        shadowOf(service).setWindows(windows.toList())
    }

    private fun applicationWindow(id: Int, focused: Boolean) = AccessibilityWindowInfo.obtain().also {
        shadowOf(it).apply {
            setId(id)
            setBoundsInScreen(Rect(0, 0, 400, 800))
            setActive(focused)
            setFocused(focused)
            setType(AccessibilityWindowInfo.TYPE_APPLICATION)
        }
    }

    private fun pass(millis: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)
    }

    private fun Waiting.assertStillWaiting() {
        // A pause reaches the Task state asynchronously, so give a wrong one time to show up.
        repeat(20) {
            pass(10)
            Thread.sleep(10)
        }
        assertEquals("expected the read to still wait for its target",
            HostUiKind.UiOperationConsent, task.state.value.pendingHostUi?.kind)
    }

    private fun Waiting.assertPaused(category: String, kind: HostUiKind = HostUiKind.UiOperationPaused) {
        await { task.state.value.pendingHostUi?.kind == kind || task.state.value.result != null }
        assertEquals(category, task.state.value.pendingHostUi?.category)
        assertTrue(overlayWindows().isEmpty())
    }

    private fun Waiting.assertGrantPanel() {
        await {
            overlayWindows().isNotEmpty() ||
                task.state.value.pendingHostUi?.kind == HostUiKind.UiOperationPaused
        }
        assertTrue("expected the overlay, got ${task.state.value.pendingHostUi}", overlayWindows().isNotEmpty())
        exposeOverlayWindows(service)
        await { overlayWindows().flatMap(::labels).any { it.text == "Grant for this task" && it.width > 0 } }
        pass(700)
        assertEquals(HostUiKind.UiOperationGrant, task.state.value.pendingHostUi?.kind)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedClickRunsOnceAndReturnsAcceptedForegroundAndNewTree() {
        approveSearchClick(consequential = false, approval = "Approve action")
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun declaredConsequentialClickRequiresOnceEvenOnSearch() {
        approveSearchClick(consequential = true, approval = "Approve once")
    }

    private fun approveSearchClick(consequential: Boolean, approval: String) {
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
                                    """{"action":"click","consequential":$consequential,"number":2,"explanation":"I will activate the search button."}""")))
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
                val approve = overlayButton(approval)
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
                                    """{"action":"type","consequential":false,"number":2,"submit_number":3,"text":"Not delivered","explanation":"I will search the orders for the not delivered ones."}""")))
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
                assertActionOutline(SEARCH_RECT, SEARCH_BUTTON_RECT)
                val fixtureView = ordersFixtureView(host, mixedRows = false)
                captureTarget("08-action-approval", fixtureView)
                captureTarget("08-action-approval-effects", fixtureView, atBottom = true)
                touch(approve)
                await { task.state.value.result != null }
                val completed = (task.state.value.result as TaskResult.Completed).text
                // The stateless shadow node does not retain ACTION_SET_TEXT, so the post-type
                // re-read verification honestly reports action_failed (never a guessed
                // success); both approved effects are still reported exactly once. This
                // negative path is preserved alongside the stateful positive tests below.
                assertTrue("expected action_failed, was $completed", completed.contains("\"status\":\"action_failed\""))
                assertTrue("expected executed type attempt, was $completed", completed.contains("\"executed\":true"))
                assertTrue("expected both effects, was $completed",
                    completed.contains("Enter text") && completed.contains("to submit"))
            } finally {
                service.onDestroy()
            }
        }
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedTypeAndSubmitOnStatefulFixtureActsOnceAndReturnsFilteredOrders() {
        val state = StatefulOrders()
        val completed = runTypeScenario(combined = true, state = state, capture = true)
        assertTrue("expected acted, was $completed", completed.contains("\"status\":\"acted\""))
        assertTrue("expected accepted, was $completed", completed.contains("\"accepted\":true"))
        assertTrue("expected filtered B24, was $completed", completed.contains("Order B24"))
        assertTrue("expected filtered D42, was $completed", completed.contains("Order D42"))
        assertFalse("delivered A17 must be filtered out, was $completed", completed.contains("Order A17"))
        assertFalse("delivered C31 must be filtered out, was $completed", completed.contains("Order C31"))
        assertEquals("exactly one type effect, was $completed", 1, state.typeCount)
        assertEquals("exactly one submit effect, was $completed", 1, state.submitCount)
        assertEquals("Not delivered", state.enteredText)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvedStandaloneTypeOnStatefulFixtureActsAndReadsBackEnteredText() {
        val state = StatefulOrders()
        val completed = runTypeScenario(combined = false, state = state, capture = false)
        assertTrue("expected acted, was $completed", completed.contains("\"status\":\"acted\""))
        assertTrue("expected accepted, was $completed", completed.contains("\"accepted\":true"))
        // Post-type readback from the fresh node read: the search field's own text is
        // returned in the new tree, on the still-mixed list (no submit was approved).
        assertTrue("expected entered text read back, was $completed", completed.contains("Not delivered"))
        assertTrue("expected mixed B24 still present, was $completed", completed.contains("Order B24"))
        assertEquals(1, state.typeCount)
        assertEquals("standalone type must never submit, was $completed", 0, state.submitCount)
        assertEquals("Not delivered", state.enteredText)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun submitWaitsForTheFieldToReportTheTypedText() {
        val state = StatefulOrders().apply { readbackDelayMillis = 300 }
        val completed = runTypeScenario(combined = true, state = state, capture = false)
        assertTrue("expected acted, was $completed", completed.contains("\"status\":\"acted\""))
        assertTrue("expected filtered D42, was $completed", completed.contains("Order D42"))
        assertFalse("delivered A17 must be filtered out, was $completed", completed.contains("Order A17"))
        assertEquals("exactly one type effect, was $completed", 1, state.typeCount)
        assertEquals("exactly one submit effect, was $completed", 1, state.submitCount)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun fieldThatNeverReportsTheTypedTextIsNeverSubmitted() {
        val state = StatefulOrders().apply { readbackDelayMillis = 600_000 }
        val completed = runTypeScenario(combined = true, state = state, capture = false)
        assertTrue("expected action_failed, was $completed", completed.contains("\"status\":\"action_failed\""))
        assertEquals("exactly one type effect, was $completed", 1, state.typeCount)
        assertEquals("unverified text must never be submitted, was $completed", 0, state.submitCount)
    }

    /**
     * Drives the actual SDK through read consent and one approved type action against the
     * stateful synthetic fixture. The fixture shadow retains ACTION_SET_TEXT and, on the
     * Search click, swaps the window root to the filtered list. No outcome is hardcoded:
     * acted/filtered evidence only appears if the SDK's own post-type readback and
     * submit gating pass against the fresh node reads.
     */
    private fun runTypeScenario(combined: Boolean, state: StatefulOrders, capture: Boolean): String {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                val submitArg = if (combined) """"submit_number":3,""" else ""
                val inquiry = Inquiry(host, mapOf("fixture" to {
                    ToolModelClient { request, emit ->
                        val previous = request.history.lastOrNull()
                        when {
                            previous == null -> emit(ModelOutput.Call(ToolCall("read", "read_fixture",
                                """{"explanation":"I need the latest numbered screen before acting."}""")))
                            previous.call.name == "read_fixture" ->
                                emit(ModelOutput.Call(ToolCall("act", "operate_fixture",
                                    """{"action":"type","consequential":false,"number":2,$submitArg"text":"Not delivered","explanation":"I will search the orders for the not delivered ones."}""")))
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
                showWindow(service, target, searchField = true, stateful = state)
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
                showWindow(service, target, searchField = true, stateful = state)
                await { overlayWindows().isNotEmpty() }
                exposeOverlayWindows(service)
                val approve = overlayButton("Approve once")
                val panelTexts = overlayWindows().flatMap(::labels).map { it.text.toString() }
                assertTrue("preview must show the full synthetic search text, was $panelTexts",
                    panelTexts.any { it.contains("Not delivered") })
                if (combined) {
                    assertActionOutline(SEARCH_RECT, SEARCH_BUTTON_RECT)
                    val fixtureView = ordersFixtureView(host, mixedRows = true)
                    captureTarget("09-action-approval", fixtureView)
                    captureTarget("09-action-approval-effects", fixtureView, atBottom = true)
                } else {
                    assertActionOutline(SEARCH_RECT, null)
                }
                touch(approve)
                await { task.state.value.result != null }
                return (task.state.value.result as TaskResult.Completed).text
            } finally {
                service.onDestroy()
            }
        }
    }

    /**
     * The action-approval outline frame must use the verified visible bounds of the
     * addressed field/control (expanded slightly so the stroke is visible), not the
     * whole screen, and the panel must not cover the addressed bounds. Coordinates are
     * asserted for display only; acting is always by numbered node, never by position.
     */
    private fun assertActionOutline(primary: Rect, secondary: Rect?) {
        val union = if (secondary == null) Rect(primary) else Rect(primary).apply { union(secondary) }
        val expected = Rect(union.left - 4, union.top - 4, union.right + 4, union.bottom + 4)
        fun params(name: String) = overlayWindows().map { it.layoutParams as WindowManager.LayoutParams }
            .lastOrNull { (it.title?.toString() ?: "").contains(name) }
            ?: error("missing overlay window $name, got ${overlayWindows().map { (it.layoutParams as WindowManager.LayoutParams).title }}")
        val frame = params("outline")
        assertEquals("outline x", expected.left, frame.x)
        assertEquals("outline y", expected.top, frame.y)
        assertEquals("outline width", expected.width(), frame.width)
        assertEquals("outline height", expected.height(), frame.height)
        val panel = params("consent")
        val panelRect = Rect(panel.x, panel.y, panel.x + panel.width, panel.y + panel.height)
        assertFalse("panel must not hide the addressed control $union, panel=$panelRect",
            Rect.intersects(panelRect, union))
    }

    /** Actual Views of the synthetic Orders screen, laid out at the node bounds asserted above. */
    private fun ordersFixtureView(host: Activity, mixedRows: Boolean): View {
        fun place(parent: FrameLayout, view: View, rect: Rect) {
            parent.addView(view, FrameLayout.LayoutParams(rect.width(), rect.height()).apply {
                leftMargin = rect.left; topMargin = rect.top
            })
        }
        return FrameLayout(host).apply {
            setBackgroundColor(Color.rgb(238, 246, 241))
            place(this, TextView(host).apply {
                text = "Orders"; textSize = 24f
                setTextColor(Color.rgb(20, 45, 38))
            }, HEADING_RECT)
            place(this, EditText(host).apply {
                hint = "Search orders"; textSize = 18f
                setTextColor(Color.rgb(20, 45, 38))
                setHintTextColor(Color.rgb(90, 110, 100))
                setBackgroundColor(Color.WHITE)
            }, SEARCH_RECT)
            place(this, Button(host).apply {
                text = "Search"; textSize = 16f
            }, SEARCH_BUTTON_RECT)
            if (mixedRows) {
                val rows = listOf("Order A17", "Delivered", "Order B24", "Not delivered",
                    "Order C31", "Delivered", "Order D42", "Not delivered")
                rows.forEachIndexed { index, row ->
                    place(this, TextView(host).apply {
                        text = row; textSize = 16f
                        setTextColor(Color.rgb(20, 45, 38))
                    }, rowRect(index))
                }
            }
        }
    }

    /**
     * Genuine full-viewport capture: the synthetic Orders fixture drawn first, then the
     * real SDK overlay windows (outline frame and consent panel, with its persistent
     * header and action row) at their actual window positions. The panel ScrollView is
     * scrolled to the top or the bottom so the full input and both effects are shown
     * across the two captures; nothing is rescaled or drawn from the inner body alone.
     */
    private fun captureTarget(name: String, fixture: View, atBottom: Boolean = false) {
        val directory = System.getenv("INQUIRY_LOGISTICS_OVERLAY_FRAMES")?.let(::File) ?: return
        directory.mkdirs()
        val frame = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888)
        try {
            frame.eraseColor(Color.rgb(217, 232, 235))
            val canvas = Canvas(frame)
            drawView(canvas, fixture, 0, 0, 400, 800)
            overlayWindows().forEach { view ->
                val window = view.layoutParams as WindowManager.LayoutParams
                val scroll = findScrollView(view)
                if (scroll != null && scroll.childCount > 0) {
                    // Lay the panel out at its real window size, measure its body at full
                    // content height, scroll the real ScrollView to the top or bottom of
                    // that range, re-layout (the ScrollView positions its child by the
                    // scroll offset), then draw the panel as-is at its window position.
                    // The persistent header and action row stay outside the ScrollView.
                    view.measure(
                        View.MeasureSpec.makeMeasureSpec(window.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(window.height, View.MeasureSpec.EXACTLY),
                    )
                    view.layout(0, 0, window.width, window.height)
                    val body = scroll.getChildAt(0)
                    body.measure(
                        View.MeasureSpec.makeMeasureSpec(scroll.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(10000, View.MeasureSpec.AT_MOST),
                    )
                    val maxScroll = maxOf(0, body.measuredHeight - scroll.height)
                    scroll.scrollTo(0, if (atBottom) maxScroll else 0)
                    view.layout(0, 0, window.width, window.height)
                    canvas.save()
                    canvas.translate(window.x.toFloat(), window.y.toFloat())
                    view.draw(canvas)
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
        // Restore the natural top scroll position after an effects capture.
        overlayWindows().forEach { findScrollView(it)?.scrollTo(0, 0) }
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
                                """{"action":"open_app","consequential":false,"explanation":"I will open the synthetic Logistics app."}""")))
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
                // The Host App is in front at Continue; the User reaches the Target App afterwards.
                fun continueThenReachTarget(sensitive: Boolean) {
                    shadowOf(service).setWindows(emptyList())
                    click("Sensitive screen", "Continue")
                    inquiry.tools.hostUi.detach(host)
                    await { service.serviceInfo.eventTypes != 0 }
                    showWindow(service, target, sensitive = sensitive)
                }
                val firstRequest = task.state.value.pendingHostUi!!
                val firstPrompt = dialog("Sensitive screen")
                continueThenReachTarget(sensitive = true)
                inquiry.tools.hostUi.attach(host)
                // Still sensitive: a fresh handoff prompt, no polling-driven continuation, no relaunch.
                // The first request and dialog can outlive the click, so only a new pair proves the
                // sensitive screen was checked again before the fixture is allowed to change.
                await {
                    val request = task.state.value.pendingHostUi
                    val prompt = ShadowDialog.getLatestDialog()
                    request?.kind == HostUiKind.SensitiveScreen && request.id != firstRequest.id &&
                        prompt !== firstPrompt && prompt.isShowing && task.state.value.result == null
                }
                assertEquals(firstRequest.category, task.state.value.pendingHostUi?.category)
                assertEquals(1, launches())
                // Leaving the sensitive screen and continuing once more recovers safely, still
                // without replaying the launch or leaking the sensitive content.
                continueThenReachTarget(sensitive = false)
                inquiry.tools.hostUi.attach(host)
                await { task.state.value.result != null }
                val completed = (task.state.value.result as TaskResult.Completed).text
                // Continue alone never authorizes releasing a tree: the completed handoff
                // reports the launch honestly (status=launched, no tree, not observed).
                // Any tree must come from a later fresh read with its own one-read approval.
                assertTrue("expected launched status, was $completed", completed.contains("\"status\":\"launched\""))
                assertTrue("expected launched preserved, was $completed", completed.contains("\"launched\":true"))
                assertTrue("expected executed false, was $completed", completed.contains("\"executed\":false"))
                assertTrue("expected handoff completed, was $completed", completed.contains("\"handoff\":\"completed\""))
                assertTrue("expected null tree, was $completed", completed.contains("\"tree\":null"))
                assertFalse("launch without a tree must not claim observed, was $completed",
                    completed.contains("\"status\":\"observed\""))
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
                                    """{"action":"click","consequential":false,"number":2,"explanation":"I will activate the search button."}""")))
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

    private fun rowRect(index: Int): Rect {
        val top = 174 + index * 26
        return Rect(16, top, 384, top + 26)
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

    /** Mutable observation of the stateful fixture shadow, asserted by the positive tests. */
    private class StatefulOrders {
        var enteredText: String? = null
        var typeCount = 0
        var submitCount = 0

        /** A device field reports its new text only some time after ACTION_SET_TEXT returns. */
        var readbackDelayMillis = 0L
    }

    private fun showWindow(
        service: AccessibilityService,
        target: ComponentName,
        sensitive: Boolean = false,
        heading: String = "Orders",
        searchField: Boolean = false,
        stateful: StatefulOrders? = null,
    ) {
        val window = AccessibilityWindowInfo.obtain()
        shadowOf(window).apply {
            setId(3)
            setBoundsInScreen(Rect(0, 0, 400, 800))
            setActive(true)
            setFocused(true)
            setType(AccessibilityWindowInfo.TYPE_APPLICATION)
        }
        fun node(id: String, role: String, bounds: Rect? = null) = AccessibilityNodeInfo.obtain().apply {
            packageName = target.packageName
            className = role
            viewIdResourceName = "${target.packageName}:id/$id"
            isVisibleToUser = true
            shadowOf(this).setAccessibilityWindowInfo(window)
            if (bounds != null) {
                AccessibilityNodeInfo::class.java
                    .getDeclaredMethod("setBoundsInScreen", Rect::class.java)
                    .apply { isAccessible = true }
                    .invoke(this, bounds)
            }
        }
        fun filteredRoot(): AccessibilityNodeInfo {
            val filtered = node("fixture_orders", "android.widget.LinearLayout")
            shadowOf(filtered).addChild(node("fixture_heading", "android.widget.TextView", HEADING_RECT).apply { text = heading })
            shadowOf(filtered).addChild(node("fixture_search", "android.widget.EditText", SEARCH_RECT).apply {
                text = stateful?.enteredText.orEmpty()
                hintText = "Search orders"
                isEditable = true
                addAction(AccessibilityNodeInfo.ACTION_SET_TEXT)
            })
            shadowOf(filtered).addChild(node("fixture_search_button", "android.widget.Button", SEARCH_BUTTON_RECT).apply {
                text = "Search"
                isClickable = true
                addAction(AccessibilityNodeInfo.ACTION_CLICK)
            })
            // The fixture list filtered to the searched status, as the real app shows.
            listOf("Order B24", "Not delivered", "Order D42", "Not delivered").forEachIndexed { index, row ->
                shadowOf(filtered).addChild(node("fixture_row_$index", "android.widget.TextView", rowRect(index)).apply { text = row })
            }
            return filtered
        }
        val root = node("fixture_orders", "android.widget.LinearLayout")
        shadowOf(root).addChild(node("fixture_heading", "android.widget.TextView", HEADING_RECT).apply { text = heading })
        if (sensitive) {
            shadowOf(root).addChild(node("fixture_secret", "android.widget.EditText").apply {
                text = "secret"
                isPassword = true
            })
        }
        if (searchField) {
            val searchNode = node("fixture_search", "android.widget.EditText", SEARCH_RECT).apply {
                text = ""
                hintText = "Search orders"
                isEditable = true
                addAction(AccessibilityNodeInfo.ACTION_SET_TEXT)
            }
            if (stateful != null) {
                // Stateful fixture shadow: retaining the entered text is the faithfully
                // simulated EditText behaviour the stateless shadow lacked. The next fresh
                // traversal (post-type readback) therefore reads the approved text back.
                shadowOf(searchNode).setOnPerformActionListener { action, args ->
                    if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                        val entered = args?.getCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)?.toString().orEmpty()
                        stateful.enteredText = entered
                        stateful.typeCount++
                        if (stateful.readbackDelayMillis == 0L) searchNode.text = entered
                        else Handler(Looper.getMainLooper())
                            .postDelayed({ searchNode.text = entered }, stateful.readbackDelayMillis)
                        true
                    } else {
                        false
                    }
                }
            }
            shadowOf(root).addChild(searchNode)
        }
        val searchButton = node("fixture_search_button", "android.widget.Button", SEARCH_BUTTON_RECT).apply {
            text = "Search"
            isClickable = true
            addAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        if (stateful != null) {
            shadowOf(searchButton).setOnPerformActionListener { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                    stateful.submitCount++
                    if (stateful.enteredText == "Not delivered") {
                        shadowOf(window).setRoot(filteredRoot())
                        shadowOf(service).setWindows(listOf(window))
                    }
                    true
                } else {
                    false
                }
            }
        }
        shadowOf(root).addChild(searchButton)
        if (stateful != null && searchField) {
            val rows = listOf("Order A17", "Delivered", "Order B24", "Not delivered",
                "Order C31", "Delivered", "Order D42", "Not delivered")
            rows.forEachIndexed { index, row ->
                shadowOf(root).addChild(node("fixture_row_$index", "android.widget.TextView", rowRect(index)).apply { text = row })
            }
        }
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
        val deadline = System.nanoTime() + 40_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertTrue("Timed out", condition())
    }

    private companion object {
        const val HOME_PACKAGE = "com.example.home"

        // Visible bounds shared by the synthetic node tree and the capture fixture view.
        // Display/outline assertions only; actions are never performed by coordinates.
        val HEADING_RECT = Rect(16, 16, 384, 56)
        val SEARCH_RECT = Rect(16, 64, 384, 114)
        val SEARCH_BUTTON_RECT = Rect(16, 122, 184, 166)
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
