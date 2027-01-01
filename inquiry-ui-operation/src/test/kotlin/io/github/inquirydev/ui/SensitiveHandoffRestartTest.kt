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
import android.util.SparseArray
import android.view.Display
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
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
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
    fun cancelledResultWaitLetsCleanupRunOnMain() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val running = AtomicBoolean()
            val inquiry = Inquiry(controller.get(), mapOf("fixture" to {
                ToolModelClient { _, _ ->
                    try {
                        running.set(true)
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main) {}
                    }
                }
            }), recordDirectory = Files.createTempDirectory("inquiry-sensitive-cleanup").toFile())
            val task = inquiry.submit(TaskRequest("Wait until cancelled", "fixture"))
            await { running.get() }
            assertTrue(runBlockingSdk { inquiry.cancel(task.id) })
            assertEquals(TaskResult.Cancelled, terminalResult(task))
        }
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun handoffDeadlineExpiresWhileWaitingForTheUser() = withFixture { host, target, service ->
        val records = Files.createTempDirectory("inquiry-sensitive-live-deadline").toFile()
        val (inquiry, task) = startSensitiveLaunch(host, target, service, records)
        val shadow = shadowOf(service) as ServiceConnection
        val checks = shadow.windowQueries
        try {
            await { task.state.value.result != null }
        } finally {
            runBlockingSdk { inquiry.cancel(task.id) }
        }
        assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.SensitiveHandoffExpired), task.state.value.result)
        assertNull(task.state.value.pendingHostUi)
        assertEquals(checks, shadow.windowQueries)
        val notifications = host.getSystemService(NotificationManager::class.java)
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun handoffDeadlineExpiresWhileContinueWaitsForTheTarget() = withFixture { host, target, service ->
        val records = Files.createTempDirectory("inquiry-sensitive-wait-deadline").toFile()
        val (inquiry, task) = startSensitiveLaunch(host, target, service, records)
        shadowOf(service).setWindows(emptyList())
        inquiry.tools.hostUi.attach(host)
        click("Sensitive screen", "Continue")
        inquiry.tools.hostUi.detach(host)
        val shadow = shadowOf(service) as ServiceConnection
        val checks = shadow.windowQueries
        try {
            await { task.state.value.result != null }
        } finally {
            runBlockingSdk { inquiry.cancel(task.id) }
        }
        assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.SensitiveHandoffExpired), task.state.value.result)
        assertEquals("nothing is inspected before the Target App arrives", checks, shadow.windowQueries)
    }

    // After a safe check the User is still in Logistics. That wait belongs to the same handoff.
    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun handoffDeadlineExpiresWhileTheUserStaysInTheTargetAfterASafeCheck() =
        withFixture { host, target, service ->
            val records = Files.createTempDirectory("inquiry-sensitive-return-deadline").toFile()
            val (inquiry, task) = startSensitiveLaunch(host, target, service, records, handoffMillis = 6_000)
            try {
                passCheckAndStayInTarget(inquiry, task, host, target, service)
                await { task.state.value.result != null }
                assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.SensitiveHandoffExpired), task.state.value.result)
                assertNull(task.state.value.pendingHostUi)
                assertTrue(notifications(host).isEmpty())
            } finally {
                if (task.state.value.result == null) runBlockingSdk { inquiry.cancel(task.id) }
            }
        }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun restartedLaunchDeadlineExpiresWhileTheUserStaysInTheTarget() = withFixture { host, target, service ->
        val records = Files.createTempDirectory("inquiry-restarted-return-deadline").toFile()
        val (original, task) = startSensitiveLaunch(host, target, service, records, handoffMillis = 20_000)
        val restarted = restartRecords(original, task, records)
        assertRestartedDeadline(host, target, service, restarted, task.id, setOf("operate_fixture"))
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun restartedReadDeadlineExpiresWhileTheUserStaysInTheTarget() = withFixture { host, target, service ->
        val names = setOf("read_fixture")
        val records = Files.createTempDirectory("inquiry-restarted-read-deadline").toFile()
        val original = fixtureInquiry(host, target, records) { request, emit ->
            check(request.history.isEmpty())
            emit(ModelOutput.Call(ToolCall("old-read", "read_fixture", "{}")))
        }
        original.tools.hostUi.attach(host)
        val task = original.submit(fixtureRequest(target, names).copy(
            limits = TaskLimits(sensitiveHandoffTimeoutMillis = 20_000),
        ))
        prepareRead(original, host, target, service, grant = true, sensitive = true)
        await { task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen }
        val restarted = restartRecords(original, task, records)
        assertRestartedDeadline(host, target, service, restarted, task.id, names)
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cancelEndsTheWaitForTheUserToReturnAfterASafeCheck() = withFixture { host, target, service ->
        val records = Files.createTempDirectory("inquiry-return-cancel").toFile()
        val (inquiry, task) = startSensitiveLaunch(host, target, service, records, handoffMillis = 60_000)
        passCheckAndStayInTarget(inquiry, task, host, target, service)
        val cancelled = CoroutineScope(Dispatchers.Default).async { inquiry.cancel(task.id) }
        await { cancelled.isCompleted && task.state.value.result != null }
        assertEquals(TaskResult.Cancelled, task.state.value.result)
        assertTrue(notifications(host).isEmpty())
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun totalDeadlineEndsTheWaitForTheUserToReturnAfterASafeCheck() = withFixture { host, target, service ->
        val records = Files.createTempDirectory("inquiry-return-total").toFile()
        val (inquiry, task) = startSensitiveLaunch(host, target, service, records,
            handoffMillis = 60_000, totalMillis = 8_000)
        try {
            passCheckAndStayInTarget(inquiry, task, host, target, service)
            await { task.state.value.result != null }
            assertEquals(TaskResult.LimitReached, task.state.value.result)
            assertTrue(notifications(host).isEmpty())
        } finally {
            if (task.state.value.result == null) runBlockingSdk { inquiry.cancel(task.id) }
        }
    }

    // A record saved before the field existed must not read as "no Grant was ever needed".
    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi", shadows = [ConsentedObservationTest.CountingWindow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun savedHandoffWithoutGrantHeldAndNoGrantIsTerminalOnContinue() = withFixture { host, target, service ->
        val records = Files.createTempDirectory("inquiry-old-record").toFile()
        val (original, task) = startSensitiveLaunch(host, target, service, records, handoffMillis = 60_000)
        runBlockingSdk { original.authorizations.list().forEach { assertTrue(original.authorizations.revoke(it.id)) } }
        val restarted = restartRecords(original, task, records)
        var removed = 0
        restarted.walk().filter { it.isFile }.forEach { file ->
            val saved = file.readText()
            val old = saved.replace(Regex(""","grantHeld":(true|false)|"grantHeld":(true|false),"""), "")
            if (old != saved) { removed++; file.writeText(old) }
        }
        assertTrue("the saved record carried grantHeld", removed > 0)
        val recovered = fixtureInquiry(host, target, restarted) { request, emit ->
            emit(ModelOutput.Text(request.history.single().result.value.toString()))
        }
        runBlockingSdk { recovered.authorizations.list().forEach { assertTrue(recovered.authorizations.revoke(it.id)) } }
        val resumed = requireNotNull(runBlockingSdk { recovered.resume(task.id) })
        await { resumed.state.value.pendingHostUi != null || resumed.state.value.result != null }
        val shadow = shadowOf(service) as ServiceConnection
        val checks = shadow.windowQueries
        ConsentedObservationTest.CountingWindow.reads = 0
        while (shadowOf(host.application).nextStartedActivity != null) Unit
        recovered.tools.hostUi.attach(host)
        click("Sensitive screen", "Continue")
        await { resumed.state.value.result != null }
        assertEquals("""{"status":"unavailable"}""", (resumed.state.value.result as TaskResult.Completed).text)
        assertEquals(checks, shadow.windowQueries)
        assertEquals(0, ConsentedObservationTest.CountingWindow.reads)
        assertNull(shadowOf(host.application).nextStartedActivity)
        assertEquals(0, service.serviceInfo.eventTypes)
    }

    private fun notifications(host: Activity) =
        host.getSystemService(NotificationManager::class.java).activeNotifications.toList()

    /** Continue, switch to a safe Target App, and leave the User there. */
    private fun passCheckAndStayInTarget(
        inquiry: Inquiry,
        task: TaskHandle,
        host: Activity,
        target: ComponentName,
        service: ScreenObservationService,
    ) {
        inquiry.tools.hostUi.attach(host)
        continueThenReachTarget(inquiry, host) { showWindow(service, target, sensitive = false) }
        await { task.state.value.result != null || task.state.value.pendingHostUi?.kind == HostUiKind.Foreground }
        assertNull("the check passed and the User is still in the Target App", task.state.value.result)
    }

    private fun assertRestartedDeadline(
        host: Activity,
        target: ComponentName,
        service: ScreenObservationService,
        records: File,
        taskId: String,
        names: Set<String>,
    ) {
        val modelCalls = AtomicInteger()
        val recovered = fixtureInquiry(host, target, records) { _, emit ->
            modelCalls.incrementAndGet()
            emit(ModelOutput.Text("The model must not continue"))
        }
        val resumed = requireNotNull(runBlockingSdk { recovered.resume(taskId) })
        try {
            await { resumed.state.value.pendingHostUi != null || resumed.state.value.result != null }
            passCheckAndStayInTarget(recovered, resumed, host, target, service)
            await { resumed.state.value.result != null }
            assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.SensitiveHandoffExpired), resumed.state.value.result)
            assertNull(resumed.state.value.pendingHostUi)
            assertEquals(0, modelCalls.get())
            assertTrue(notifications(host).isEmpty())
        } finally {
            if (resumed.state.value.result == null) runBlockingSdk { recovered.cancel(taskId) }
        }
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun handoffDeadlineExpiresAcrossRestartWithoutReadingOrCallingTheModel() = withFixture { host, target, service ->
        val records = Files.createTempDirectory("inquiry-sensitive-deadline").toFile()
        val (original, task) = startSensitiveLaunch(host, target, service, records)
        val restarted = restartRecords(original, task, records)
        val savedPending = restarted.resolve("${task.id}.json").readText()
        Thread.sleep(2_100)
        val modelCalls = AtomicInteger()
        val recovered = fixtureInquiry(host, target, restarted) { _, _ -> modelCalls.incrementAndGet() }
        val shadow = shadowOf(service) as ServiceConnection
        val checks = shadow.windowQueries
        val resumed = requireNotNull(runBlockingSdk { recovered.resume(task.id) })
        await {
            resumed.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen || resumed.state.value.result != null
        }
        try {
            assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.SensitiveHandoffExpired), resumed.state.value.result)
        } finally {
            runBlockingSdk { recovered.cancel(task.id) }
        }
        assertEquals(0, modelCalls.get())
        assertEquals(checks, shadow.windowQueries)
        assertTrue(overlayWindows().isEmpty())
        val handoff = Json.parseToJsonElement(savedPending).jsonObject.getValue("checkpoint").jsonObject
            .getValue("sensitiveHandoff").jsonObject
        assertTrue(handoff.getValue("deadlineEpochMillis").jsonPrimitive.long <= System.currentTimeMillis())
        assertFalse(savedPending.contains("old launch preview"))
        assertFalse(savedPending.contains("secret"))
        val saved = restarted.resolve("${task.id}.json").readText()
        assertFalse(saved.contains("old launch preview"))
        assertFalse(saved.contains("secret"))
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun approvalBeforeSensitiveSwitchCannotReplayAfterRestart() = withFixture { host, target, service ->
        val names = setOf("read_fixture", "operate_fixture")
        val records = Files.createTempDirectory("inquiry-sensitive-action").toFile()
        val effects = AtomicInteger()
        val original = fixtureInquiry(host, target, records) { request, emit ->
            when (request.history.size) {
                0 -> emit(ModelOutput.Call(ToolCall("old-read", "read_fixture", "{}")))
                1 -> emit(ModelOutput.Call(typeCall("old-type", "original search query")))
                else -> error("The model ran during the handoff")
            }
        }
        original.tools.hostUi.attach(host)
        val task = original.submit(fixtureRequest(target, names))
        prepareRead(original, host, target, service, grant = true)
        original.tools.hostUi.attach(host)
        prepareType(target, service, effects)
        val approved = overlayButton("Approve once")
        // Dispatch the approval while the main looper is paused, then change the
        // window before allowing the continuation to perform its execution check.
        approved.background = null
        approved.stateListAnimator = null
        runBlockingSdk { withContext(Dispatchers.Default) { touch(approved) } }
        showWindow(service, target, sensitive = true, preserveOverlay = true, effects = effects)
        original.tools.hostUi.detach(host)
        await { task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen || task.state.value.result != null }
        assertEquals(HostUiKind.SensitiveScreen, task.state.value.pendingHostUi?.kind)
        assertNull(task.state.value.pendingApproval)
        assertEquals(0, effects.get())
        assertFalse(approved.isAttachedToWindow)
        assertFalse(records.resolve("${task.id}.json").readText().contains("original search query"))

        val restarted = restartRecords(original, task, records)
        val modelCalls = AtomicInteger()
        val recovered = fixtureInquiry(host, target, restarted) { request, emit ->
            val observation = request.history.last().result.value.toString()
            when (modelCalls.incrementAndGet()) {
                1 -> {
                    assertTrue(observation.contains("\"status\":\"handoff_completed\""))
                    assertTrue(observation.contains("\"tree\":null"))
                    assertFalse(request.history.toString().contains("original search query"))
                    emit(ModelOutput.Call(typeCall("unread-type", "fresh search query")))
                }
                2 -> {
                    assertTrue(observation.contains("number_not_in_model_snapshot"))
                    emit(ModelOutput.Call(ToolCall("new-read", "read_fixture", "{}")))
                }
                3 -> {
                    assertTrue(observation.contains("Search orders"))
                    emit(ModelOutput.Call(typeCall("new-type", "fresh search query")))
                }
                else -> emit(ModelOutput.Text(observation))
            }
        }
        val resumed = requireNotNull(runBlockingSdk { recovered.resume(task.id) })
        await { resumed.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen || resumed.state.value.result != null }
        assertNull(resumed.state.value.result)
        assertEquals(0, modelCalls.get())
        recovered.tools.hostUi.attach(host)
        continueThenReachTarget(recovered, host) { showWindow(service, target, effects = effects) }
        recovered.tools.hostUi.attach(host)
        prepareType(target, service, effects)
        await {
            modelCalls.get() == 2 || resumed.state.value.result != null ||
                overlayWindows().flatMap(::labels).any { it.text == "Approve once" }
        }
        if (modelCalls.get() != 2) {
            runBlockingSdk { recovered.cancel(task.id) }
            assertEquals("A guessed number must fail before a new approval can be shown", 2, modelCalls.get())
        }
        assertEquals(0, effects.get())
        prepareRead(recovered, host, target, service, grant = false)
        recovered.tools.hostUi.attach(host)
        prepareType(target, service, effects)
        val fresh = overlayButton("Approve once")
        assertTrue(overlayWindows().flatMap(::labels).any { it.text.contains("fresh search query") })
        assertEquals(0, effects.get())
        touch(fresh)
        await { resumed.state.value.result != null }
        assertTrue(resumed.state.value.result is TaskResult.Completed)
        assertEquals(1, effects.get())
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun restartedLaunchThatNeverHeldAGrantContinuesWithoutReading() = withFixture { host, target, service ->
        val records = Files.createTempDirectory("inquiry-pause-before-grant").toFile()
        val original = fixtureInquiry(host, target, records) { request, emit ->
            check(request.history.isEmpty())
            emit(ModelOutput.Call(ToolCall("old-launch", "operate_fixture",
                """{"action":"open_app","consequential":false}""")))
        }
        original.tools.hostUi.attach(host)
        val task = original.submit(fixtureRequest(target, setOf("operate_fixture", "read_fixture")))
        click("Operate Logistics screen", "Prepare action")
        await { service.serviceInfo.eventTypes != 0 }
        original.tools.hostUi.detach(host)
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = "com.example.other"
            className = "com.example.other.Main"
        })
        await { task.state.value.pendingHostUi?.kind == HostUiKind.UiOperationPaused }
        val restarted = restartRecords(original, task, records)
        val recovered = fixtureInquiry(host, target, restarted) { request, emit ->
            emit(ModelOutput.Text(request.history.single().result.value.toString()))
        }
        val resumed = requireNotNull(runBlockingSdk { recovered.resume(task.id) })
        await { resumed.state.value.pendingHostUi != null || resumed.state.value.result != null }
        assertNull(resumed.state.value.result)
        val shadow = shadowOf(service) as ServiceConnection
        val checks = shadow.windowQueries
        recovered.tools.hostUi.attach(host)
        click("Screen reading paused", "Continue")
        await { resumed.state.value.result != null }
        val completed = (resumed.state.value.result as TaskResult.Completed).text
        assertTrue(completed, completed.contains("\"status\":\"launched\""))
        assertTrue(completed, completed.contains("\"tree\":null"))
        assertEquals(checks, shadow.windowQueries)
        assertTrue(overlayWindows().isEmpty())
    }

    @Test
    @Config(qualifiers = "w420dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun restartedReadWaitsForContinueAndRequiresFreshReadApproval() = withFixture { host, target, service ->
        val names = setOf("read_fixture")
        val records = Files.createTempDirectory("inquiry-sensitive-read").toFile()
        val original = fixtureInquiry(host, target, records) { request, emit ->
            check(request.history.isEmpty())
            emit(ModelOutput.Call(ToolCall("old-read", "read_fixture", """{"explanation":"old read preview"}""")))
        }
        original.tools.hostUi.attach(host)
        val task = original.submit(fixtureRequest(target, names))
        prepareRead(original, host, target, service, grant = true, sensitive = true)
        await { task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen }
        val restarted = restartRecords(original, task, records)
        val modelCalls = AtomicInteger()
        val recovered = fixtureInquiry(host, target, restarted) { request, emit ->
            when (modelCalls.incrementAndGet()) {
                1 -> {
                    val result = request.history.single().result
                    val observation = result.value.toString()
                    if (observation.contains("\"status\":\"handoff_completed\"") &&
                        observation.contains("\"tree\":null") &&
                        !request.history.toString().contains("old read preview") && request.images.isEmpty()
                    ) {
                        emit(ModelOutput.Call(ToolCall("fresh-read", "read_fixture", "{}")))
                    } else {
                        emit(ModelOutput.Text("Unexpected recovery exchange"))
                    }
                }
                else -> emit(ModelOutput.Text(request.history.last().result.value.toString()))
            }
        }
        val shadow = shadowOf(service) as ServiceConnection
        val checksAtRestart = shadow.windowQueries
        val parked = requireNotNull(runBlockingSdk { recovered.get(task.id) })
        assertEquals(HostUiKind.SensitiveScreen, parked.state.value.pendingHostUi?.kind)
        val resumed = requireNotNull(runBlockingSdk { recovered.resume(task.id) })
        await { resumed.state.value.pendingHostUi != null || resumed.state.value.result != null }
        assertEquals("Resume must wait for Continue before calling the model", 0, modelCalls.get())
        assertEquals(HostUiKind.SensitiveScreen, resumed.state.value.pendingHostUi?.kind)
        assertEquals(checksAtRestart, shadow.windowQueries)
        assertTrue(overlayWindows().isEmpty())

        recovered.tools.hostUi.attach(host)
        val firstPrompt = resumed.state.value.pendingHostUi?.id
        continueThenReachTarget(recovered, host) { showWindow(service, target, sensitive = true) }
        await {
            resumed.state.value.pendingHostUi?.let { it.kind == HostUiKind.SensitiveScreen && it.id != firstPrompt } == true
        }
        assertEquals(0, modelCalls.get())
        assertTrue(shadow.windowQueries > checksAtRestart)
        assertEquals("protected_input", resumed.state.value.pendingHostUi?.category)

        recovered.tools.hostUi.attach(host)
        continueThenReachTarget(recovered, host) { showWindow(service, target, sensitive = false) }
        recovered.tools.hostUi.attach(host)
        await { resumed.state.value.pendingHostUi?.kind == HostUiKind.ScreenTakeover || resumed.state.value.result != null }
        assertEquals(1, modelCalls.get())
        prepareRead(recovered, host, target, service, grant = false, approve = false)
        assertEquals(1, modelCalls.get())
        assertNull(resumed.state.value.result)
        touch(overlayButton("Approve one read"))
        await { resumed.state.value.result != null }
        val result = (resumed.state.value.result as TaskResult.Completed).text
        assertTrue(result.contains("Search orders"))
        assertFalse(result.contains("secret"))
    }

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
                                """{"action":"open_app","consequential":false,"explanation":"$explanation"}""")))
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
                terminalResult(task)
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
                // The service may not be ready on restart. A parked handoff must still wait for Continue.
                val available = AtomicBoolean(false)
                UiOperation.install(host, secondInquiry, "read_fixture", target, 0, "operate_fixture",
                    emptySet(), available::get)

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
                available.set(true)
                val firstRequestId = resumed.state.value.pendingHostUi?.id
                secondInquiry.tools.hostUi.attach(host)
                continueThenReachTarget(secondInquiry, host) { showWindow(service, target, sensitive = true) }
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
                continueThenReachTarget(secondInquiry, host) { showWindow(service, target, sensitive = false) }
                secondInquiry.tools.hostUi.attach(host)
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

    // The result is published only after cancellation cleanup unwinds, which can need Main.
    // Blocking Main on awaitResult() would deadlock, so idle it (bounded by await) until done.
    private fun terminalResult(task: TaskHandle): TaskResult {
        val result = CoroutineScope(Dispatchers.Unconfined).async { task.awaitResult() }
        try {
            await { result.isCompleted }
            return runBlockingSdk { result.await() }
        } finally {
            result.cancel()
        }
    }

    private fun withFixture(block: (Activity, ComponentName, ScreenObservationService) -> Unit) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val target = installSyntheticTarget(host)
            val service = Robolectric.setupService(ScreenObservationService::class.java)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            try {
                block(host, target, service)
            } finally {
                service.onDestroy()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    private fun fixtureInquiry(
        host: Activity,
        target: ComponentName,
        records: File,
        generate: suspend (ModelRequest, suspend (ModelOutput) -> Unit) -> Unit,
    ): Inquiry = Inquiry(host, mapOf("fixture" to {
        ToolModelClient { request, emit ->
            generate(request, emit)
            TokenUsage(1, 1)
        }
    }), recordDirectory = records).also {
        UiOperation.install(host, it, "read_fixture", target, 0, "operate_fixture", emptySet()) { true }
    }

    private fun fixtureRequest(target: ComponentName, names: Set<String>) = TaskRequest(
        "Use the synthetic orders", "fixture", integrations = names, allowedApps = setOf(target.packageName),
        targetApps = names.associateWith { target.packageName },
    )

    private fun startSensitiveLaunch(
        host: Activity,
        target: ComponentName,
        service: ScreenObservationService,
        records: File,
        handoffMillis: Long = 2_000,
        totalMillis: Long? = null,
    ): Pair<Inquiry, TaskHandle> {
        val inquiry = fixtureInquiry(host, target, records) { request, emit ->
            check(request.history.isEmpty())
            emit(ModelOutput.Call(ToolCall("old-launch", "operate_fixture",
                """{"action":"open_app","consequential":false,"explanation":"old launch preview"}""")))
        }
        inquiry.tools.hostUi.attach(host)
        val task = inquiry.submit(fixtureRequest(target, setOf("operate_fixture")).copy(
            limits = TaskLimits(sensitiveHandoffTimeoutMillis = handoffMillis, totalTimeoutMillis = totalMillis),
        ))
        click("Operate Logistics screen", "Prepare action")
        await { service.serviceInfo.eventTypes != 0 }
        inquiry.tools.hostUi.detach(host)
        showWindow(service, target, sensitive = true)
        await { overlayWindows().isNotEmpty() }
        exposeOverlayWindows(service)
        touch(overlayButton("Grant for this task"))
        await { task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen }
        return inquiry to task
    }

    private fun restartRecords(
        inquiry: Inquiry,
        task: TaskHandle,
        records: File,
    ): File {
        val restarted = Files.createTempDirectory("inquiry-sensitive-restarted").toFile()
        records.copyRecursively(restarted, overwrite = true)
        assertTrue(runBlockingSdk { inquiry.cancel(task.id) })
        assertEquals(TaskResult.Cancelled, terminalResult(task))
        return restarted
    }

    private fun typeCall(id: String, text: String) = ToolCall(
        id, "operate_fixture", """{"action":"type","consequential":false,"number":2,"text":"$text"}""",
    )

    /** The Host App is in front at Continue; the Target App is listed only after the User switches. */
    private fun continueThenReachTarget(inquiry: Inquiry, host: Activity, reach: () -> Unit) {
        val shadow = shadowOf(currentService())
        shadow.setWindows(emptyList())
        click("Sensitive screen", "Continue")
        inquiry.tools.hostUi.detach(host)
        await { (currentService() as ScreenObservationService).serviceInfo.eventTypes != 0 }
        reach()
    }

    private fun prepareType(target: ComponentName, service: ScreenObservationService, effects: AtomicInteger) {
        click("Operate Logistics screen", "Prepare action")
        await { service.serviceInfo.eventTypes != 0 }
        showWindow(service, target, effects = effects)
        await { overlayWindows().isNotEmpty() }
        exposeOverlayWindows(service)
    }

    private fun prepareRead(
        inquiry: Inquiry,
        host: Activity,
        target: ComponentName,
        service: ScreenObservationService,
        grant: Boolean,
        sensitive: Boolean = false,
        approve: Boolean = true,
    ) {
        click("Read visible screen", "Prepare read")
        inquiry.tools.hostUi.detach(host)
        await { service.serviceInfo.eventTypes != 0 }
        showWindow(service, target, sensitive)
        await { overlayWindows().isNotEmpty() }
        exposeOverlayWindows(service)
        if (grant) touch(overlayButton("Grant for this task"))
        touch(overlayButton("Order list"))
        val approval = overlayButton("Approve one read")
        if (approve) touch(approval)
    }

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
        preserveOverlay: Boolean = false,
        effects: AtomicInteger? = null,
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
        shadowOf(root).addChild(node("fixture_search", "android.widget.EditText").apply {
            hintText = "Search orders"
            isEditable = true
            addAction(AccessibilityNodeInfo.ACTION_SET_TEXT)
            setBoundsInScreen(Rect(20, 64, 230, 115))
            shadowOf(this).setOnPerformActionListener { action, _ ->
                action == AccessibilityNodeInfo.ACTION_SET_TEXT && effects?.incrementAndGet() != null
            }
        })
        val searchButton = node("fixture_search_button", "android.widget.Button").apply {
            text = "Search"
            isClickable = true
            addAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        shadowOf(root).addChild(searchButton)
        shadowOf(window).setRoot(root)
        val overlays = if (preserveOverlay) service.windowsOnAllDisplays[Display.DEFAULT_DISPLAY]
            .filter { it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY } else emptyList()
        shadowOf(service).setWindows(listOf(window) + overlays)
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
        val deadline = System.nanoTime() + 40_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertTrue("Timed out; latest dialog labels=${latestDialogLabels()}", condition())
    }

    @Implements(AccessibilityService::class)
    class ServiceConnection : ShadowAccessibilityService() {
        private var info = AccessibilityServiceInfo()
        var windowQueries = 0
            private set

        @Implementation
        fun getServiceInfo(): AccessibilityServiceInfo = info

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
