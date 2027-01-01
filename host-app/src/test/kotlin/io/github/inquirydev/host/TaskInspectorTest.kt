package io.github.inquirydev.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.Signature
import android.graphics.Rect
import android.os.SystemClock
import android.util.SparseArray
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.inquirydev.AnswerResult
import io.github.inquirydev.HostUiKind
import org.junit.Assume.assumeTrue
import org.robolectric.util.ReflectionHelpers
import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import io.github.inquirydev.ApprovalDecision
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.TaskPauseReason
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = HostApplication::class, qualifiers = "w420dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TaskInspectorTest {
    private val host get() = RuntimeEnvironment.getApplication() as HostApplication
    private val inquiry get() = host.inquiry

    @Test
    fun networkWaitCanRestoreOnceOrRequireExplicitResumeAfterExpiry() {
        host.reviewOnline.value = false
        val live = inquiry.submit(TaskRequest("Wait for a connection", NETWORK_REVIEW))
        try {
            await("Public network wait recorded") { live.state.value.pendingNetworkWait != null }
            openInspector().use { screen ->
                fun view() = screen.get()
                await("Task is listed") { view().buttons("Inspect Task").isNotEmpty() }
                view().tap("Inspect Task")
                await("Inspector identifies the network wait") { view().has("Waiting for network") }
                assertFalse(view().has("Resume Task"))
                assertFalse(view().has("Continue in Host"))
                assertNotNull(sdk { inquiry.record(live.id)?.pendingNetworkWait })
                view().capture("10-network-wait")
                screen.recreate()
                await("Recreation reattaches to the live wait") { view().has("Waiting for network") }
                host.reviewOnline.value = true
                await("Restored network completes live work") { view().has("Completed") }
            }
            host.reviewOnline.value = false
            val paused = inquiry.submit(TaskRequest("Wait until the connection expires", NETWORK_REVIEW,
                limits = TaskLimits(networkWaitTimeoutMillis = 150)))
            try {
                await("Public pause recorded") { paused.state.value.pauseReason == TaskPauseReason.NetworkTimeout }
                openInspector().use { screen ->
                    fun view() = screen.get()
                    await("Task is listed") { view().buttons("Inspect Task").isNotEmpty() }
                    view().tap("Inspect Task")
                    await("Inspector identifies the paused network wait") { view().has("Paused after network timeout") }
                    assertEquals(TaskPauseReason.NetworkTimeout, sdk { inquiry.record(paused.id)?.pauseReason })
                    view().capture("11-network-paused")
                    screen.recreate()
                    await("Recreation keeps the explicit resume action") { view().has("Resume Task") }
                    host.reviewOnline.value = true
                    assertNull(paused.state.value.result)
                    assertTrue(sdk { inquiry.awaitingResume().any { it.id == paused.id } })
                    view().tap("Resume Task")
                    confirm(AlertDialog.BUTTON_POSITIVE)
                    await("Explicit resume completed") { view().has("Completed") }
                    assertEquals(paused.id, sdk { inquiry.record(paused.id) }?.id)
                    assertTrue(paused.state.value.result is TaskResult.Completed)
                }
            } finally {
                sdk { inquiry.cancel(paused.id) }
            }
        } finally {
            host.reviewOnline.value = true
            sdk { inquiry.cancel(live.id) }
        }
    }

    @Test
    fun hostOpensTheInspectorFromItsLauncher() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val entry = activity.window.decorView.descendants().filterIsInstance<Button>()
                .firstOrNull { it.text == "Task Inspector" }
            assertNotNull("The Host screen offers Task Inspector", entry)
            entry!!.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val intent = shadowOf(activity).nextStartedActivity
            assertNotNull("The Inspector opens as a separate screen", intent)
            Robolectric.buildActivity(Class.forName(intent.component!!.className)
                .asSubclass(android.app.Activity::class.java), intent).setup().use { inspector ->
                assertNotNull(inspector.get().window.decorView.descendants().filterIsInstance<TextView>()
                    .firstOrNull { it.text == "Task Inspector" })
            }
        }
    }

    @Test
    fun waitingAndQueuedTasksOfferTheCorrectNextActionsAcrossRecreation() {
        val waiting = inquiry.submit(TaskRequest(QUESTION_DEMO_INSTRUCTION, SCRIPTED_QUESTION))
        val queued = inquiry.submit(TaskRequest("Summarize notes on Friday", SCRIPTED))
        await("SDK question and queue") {
            waiting.state.value.pendingQuestion != null && sdk { inquiry.queue().any { it.id == queued.id } }
        }
        val pending = waiting.state.value.pendingQuestion
        openInspector().use { screen ->
            fun view() = screen.get()
            await("Inspector task list") { view().has("Waiting for an answer") && view().has("Queued") }
            view().capture("01-tasks")
            view().buttons("Inspect Task")[1].performClick()
            await("Queue reason") { view().has("Waiting for another Task to release the execution slot.") }
            assertFalse(view().has("Resume Task"))
            assertFalse(view().has("Continue in Host"))
            view().capture("02-queued")
            view().tap("Cancel Task")
            confirm(AlertDialog.BUTTON_POSITIVE)
            await("Queued Task cancelled") { view().has("Cancelled") }
            assertEquals(TaskResult.Cancelled, queued.state.value.result)
            view().tap("Tasks")
            await("Question still waiting in the list") { view().has("Waiting for an answer") }
            view().buttons("Inspect Task").first().performClick()
            await("Host next action") { view().has("Continue in Host") && view().has("ask_user") }
            view().capture("03-waiting")
            screen.recreate()
            await("Inspector reattached to the same request") { view().has("Continue in Host") }
            assertEquals(pending, waiting.state.value.pendingQuestion)
            assertNull(waiting.state.value.result)
            assertEquals(listOf(waiting.id), sdk { inquiry.unfinished().map { it.id } })
            assertFalse(view().has("Resume Task"))
            view().tap("Continue in Host")
            val intent = shadowOf(view()).nextStartedActivity
            assertEquals(MainActivity::class.java.name, intent.component?.className)
            Robolectric.buildActivity(MainActivity::class.java, intent).setup().use { hostScreen ->
                val main = hostScreen.get()
                await("Host displays the existing question") { main.has("Which week should I prepare notes for?") }
                main.findViewById<EditText>(R.id.answer).setText("This week")
                main.findViewById<Button>(R.id.send_answer).performClick()
                await("Task completed after the answer") { waiting.state.value.result is TaskResult.Completed }
                assertTrue(waiting.state.value.text.contains("Preparing notes for This week."))
            }
        }
    }

    private val target = ComponentName("dev.inquiry.logistics", "dev.inquiry.logistics.LogisticsActivity")

    @Suppress("DEPRECATION")
    private fun connectLogistics(): AccessibilityService {
        val reader = runCatching {
            Class.forName("io.github.inquirydev.ui.ScreenObservationService").asSubclass(AccessibilityService::class.java)
        }.getOrNull()
        assumeTrue("The Host packages UI Operation", reader != null)
        val serviceType = checkNotNull(reader)
        val packages = shadowOf(host.packageManager)
        val signer = Signature(byteArrayOf(1))
        packages.getInternalMutablePackageInfo(host.packageName).signatures = arrayOf(signer)
        val targetApp = ApplicationInfo().apply {
            packageName = target.packageName
            uid = 12345
            enabled = true
            nonLocalizedLabel = "Synthetic Logistics"
        }
        packages.installPackage(PackageInfo().apply {
            packageName = target.packageName
            applicationInfo = targetApp
            signatures = arrayOf(signer)
            firstInstallTime = 1
            lastUpdateTime = 1
        })
        packages.addOrUpdateActivity(ActivityInfo().apply {
            packageName = target.packageName
            name = target.className
            applicationInfo = targetApp
            enabled = true
            exported = true
        })
        val serviceInfo = ServiceInfo().apply {
            packageName = host.packageName
            name = serviceType.name
            permission = Manifest.permission.BIND_ACCESSIBILITY_SERVICE
            metaData = Bundle().apply { putString("io.github.inquirydev.ui.distribution", "NON_PLAY") }
        }
        packages.addOrUpdateService(serviceInfo)
        val enabledReader = AccessibilityServiceInfo()
        ReflectionHelpers.setField(enabledReader, "mResolveInfo", ResolveInfo().apply { this.serviceInfo = serviceInfo })
        shadowOf(host.getSystemService(AccessibilityManager::class.java)).apply {
            setEnabled(true)
            setEnabledAccessibilityServiceList(listOf(enabledReader))
        }
        shadowOf(host).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS", "android.permission.POST_NOTIFICATIONS")
        val service = Robolectric.setupService(serviceType)
        ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
        return service
    }

    @Test
    @Config(sdk = [30], shadows = [ServiceConnection::class])
    @Suppress("DEPRECATION")
    fun inspectorLeavesLogisticsConsentWithTheSdkAndPreservesQueueOrder() {
        val service = connectLogistics()
        val fixture = "inspector-logistics"
        val privateScreen = "Synthetic protected delivery details"
        val recorded = host.noBackupFilesDir.resolve("inspector-logistics")
        val previous = host.inquiry
        val ran = CopyOnWriteArrayList<String>()
        val models = mapOf(
            fixture to {
                ToolModelClient { request, emit ->
                    if (request.history.isEmpty() && request.instruction == "Check order A17") {
                        emit(ModelOutput.Call(ToolCall("read", fixture, """{"explanation":"Check the delivery status."}""")))
                    } else {
                        ran += request.instruction
                        emit(ModelOutput.Text("Fixture complete"))
                    }
                    TokenUsage(1, 1)
                }
            },
        )
        val testInquiry = Inquiry(host, models, recorded)
        val ui = Class.forName("io.github.inquirydev.ui.UiOperation")
        val trusted = { host.packageManager.checkSignatures(host.packageName, target.packageName) == PackageManager.SIGNATURE_MATCH }
        fun installReader(inquiry: Inquiry) {
            ui.getMethod("install", Context::class.java, Inquiry::class.java, String::class.java, ComponentName::class.java,
                Function0::class.java).invoke(ui.getField("INSTANCE").get(null), host, inquiry, fixture, target, trusted)
        }
        installReader(testInquiry)
        host.inquiry = testInquiry
        val task = testInquiry.submit(TaskRequest("Check order A17", fixture, integrations = setOf(fixture),
            allowedApps = setOf(target.packageName), targetApps = mapOf(fixture to target.packageName)))
        val first = testInquiry.submit(TaskRequest("First queued", fixture))
        val second = testInquiry.submit(TaskRequest("Second queued", fixture))
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { main ->
                await("Host takeover prompt") { dialogHas("Prepare read") }
                dialogLabel("Prepare read").performClick()
                await("Reader awaits Logistics") { service.serviceInfo.eventTypes != 0 }
                testInquiry.tools.hostUi.detach(main.get())

                val window = AccessibilityWindowInfo.obtain()
                shadowOf(window).apply {
                    setId(3)
                    setBoundsInScreen(Rect(0, 0, 400, 800))
                    setActive(true)
                    setFocused(true)
                    setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                }
                fun switchTo(component: ComponentName, id: Int) {
                    service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                        packageName = component.packageName
                        className = component.className
                        ReflectionHelpers.setField(this, "mSourceWindowId", id)
                    })
                }
                shadowOf(service).setWindows(listOf(window))
                switchTo(target, 3)
                fun overlayLabel(text: String) = overlayLabel(service, window, task, main.get(), text)

                val grant = overlayLabel("Grant for this task")
                openInspector(task.id).use { inspector ->
                    val screen = inspector.get()
                    await("Inspector lists the active and queued tasks") { screen.buttons("Inspect Task").size == 3 }
                    screen.buttons("Inspect Task").first().performClick()
                    await("Inspector describes the Grant wait") { screen.has("Waiting for Target App Grant") }
                    assertFalse("The Host cannot grant access for the overlay", screen.has("Continue in Host"))
                    assertFalse(screen.has("Resume Task"))
                    assertEquals(listOf(first.id, second.id), sdk { testInquiry.queue().map { it.id } })
                    assertTrue(task === sdk { testInquiry.resume(task.id) })
                    assertTrue(sdk { testInquiry.authorizations.list().isEmpty() })
                    screen.capture("12-logistics-grant")

                    grant.performClick()
                    assertTrue(sdk { testInquiry.authorizations.list().isEmpty() })
                    touchOverlay(grant)
                    val choice = overlayLabel("Order details")
                    val question = checkNotNull(task.state.value.pendingQuestion)
                    await("Inspector routes the question to Logistics") { screen.has("Waiting for an answer in Logistics") }
                    assertFalse(screen.has("Continue in Host"))
                    assertFalse(screen.has(question.prompt))
                    val hostIntent = Intent(host, MainActivity::class.java).putExtra(INSPECTOR_TASK_ID, task.id)
                    Robolectric.buildActivity(MainActivity::class.java, hostIntent).setup().use { reopenedHost ->
                        val mainScreen = reopenedHost.get()
                        await("Host has attached to the same task") { mainScreen.findViewById<TextView>(R.id.progress).text == "Step 1" }
                        assertFalse(mainScreen.has(question.prompt))
                        assertFalse(mainScreen.findViewById<Button>(R.id.send_answer).isShown)
                    }
                    assertEquals(AnswerResult.NoLongerPending, sdk { task.answer(question.id, "Order details") })
                    screen.capture("13-logistics-question")
                    touchOverlay(choice)
                    val approve = overlayLabel("Approve one read")
                    await("Inspector reports the window consent") { screen.has("Waiting for screen reading consent") }
                    assertFalse(screen.has("Continue in Host"))
                    assertFalse(screen.has(privateScreen))
                    assertTrue(task === sdk { testInquiry.resume(task.id) })

                    touchOverlay(overlayLabel("Stop & pause"))
                    await("Pause removes the overlay") {
                        task.state.value.pendingHostUi?.kind == HostUiKind.UiOperationPaused && !approve.isAttachedToWindow
                    }
                    touchOverlay(approve)
                    await("Inspector directs pause review to the Host") { screen.has("Screen reading paused") }
                    assertTrue(screen.has("Continue in Host"))
                    assertFalse(screen.has("Resume Task"))
                    assertEquals(listOf(first.id, second.id), sdk { testInquiry.queue().map { it.id } })
                    assertNull(task.state.value.result)

                    screen.tap("Continue in Host")
                    val nextHost = shadowOf(screen).nextStartedActivity
                    assertEquals(MainActivity::class.java.name, nextHost.component?.className)
                    Robolectric.buildActivity(MainActivity::class.java, nextHost).setup().use {
                        await("Host displays SDK pause dialog") { dialogHas("Screen reading paused") }
                        dialogLabel("Continue").performClick()
                        await("Continuing requires another takeover confirmation") { dialogHas("Prepare read") }
                        dialogLabel("Prepare read").performClick()
                        await("Reader waits for the new target") { service.serviceInfo.eventTypes != 0 }
                        it.pause()
                        val protectedWindow = AccessibilityWindowInfo.obtain()
                        shadowOf(protectedWindow).apply {
                            setId(4)
                            setBoundsInScreen(Rect(0, 0, 400, 800))
                            setType(AccessibilityWindowInfo.TYPE_SYSTEM)
                            setRoot(AccessibilityNodeInfo.obtain().apply { text = privateScreen })
                        }
                        shadowOf(service).setWindows(listOf(protectedWindow))
                        switchTo(ComponentName("com.android.systemui", "android.hardware.biometrics.BiometricPrompt"), 4)
                        await("Protected screen hands off") { task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen }
                    }
                    inspector.recreate()
                    await("Inspector explains the protected handoff") {
                        inspector.get().has("Waiting for sensitive screen handoff")
                    }
                    assertTrue(inspector.get().has("Continue in Host"))
                    assertFalse(inspector.get().has("Resume Task"))
                    assertFalse(inspector.get().has(privateScreen))
                    assertFalse(task.state.value.steps.flatMap { it.exchanges }.any { it.result.value != null })
                    assertEquals(listOf(first.id, second.id), sdk { testInquiry.queue().map { it.id } })
                    assertTrue(task === sdk { testInquiry.resume(task.id) })

                    val waiting = sdk { testInquiry.record(task.id) }
                    assertEquals(HostUiKind.SensitiveScreen, waiting?.pendingHostUi?.kind)
                    assertFalse(waiting.toString().contains(privateScreen))
                    assertFalse(sdk { testInquiry.traces.get(task.id) }.toString().contains(privateScreen))
                    assertTrue(ran.isEmpty())
                    val recoveryRecords = host.noBackupFilesDir.resolve("inspector-recovery")
                    assertTrue(recorded.copyRecursively(recoveryRecords))
                    val restored = Inquiry(host, models, recoveryRecords)
                    installReader(restored)
                    val saved = checkNotNull(sdk { restored.get(task.id) })
                    assertTrue(saved.state.value.isInterrupted)
                    assertEquals(HostUiKind.SensitiveScreen, saved.state.value.pendingHostUi?.kind)
                    assertTrue(ran.isEmpty())

                    assertTrue(sdk { testInquiry.cancel(task.id) })
                    await("Queued tasks ran after the protected wait ended") {
                        first.state.value.result is TaskResult.Completed && second.state.value.result is TaskResult.Completed
                    }
                    assertEquals(listOf("First queued", "Second queued"), ran.toList())
                    ran.clear()
                    val resumed = checkNotNull(sdk { restored.resume(task.id) })
                    try {
                        await("Explicit recovery re-enters the sensitive handoff") {
                            resumed.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen ||
                                resumed.state.value.result != null
                        }
                        assertEquals(HostUiKind.SensitiveScreen, resumed.state.value.pendingHostUi?.kind)
                        assertNotEquals(saved.state.value.pendingHostUi?.id, resumed.state.value.pendingHostUi?.id)
                        assertNull(resumed.state.value.result)
                        assertTrue(resumed.state.value.steps.flatMap { it.exchanges }.isEmpty())
                        assertFalse(resumed.state.value.toString().contains(privateScreen))
                        assertTrue(ran.isEmpty())
                        assertEquals(0, service.serviceInfo.eventTypes)
                    } finally {
                        sdk { restored.cancel(task.id) }
                    }
                    assertEquals(TaskResult.Cancelled, sdk { resumed.awaitResult() })

                }
            }
        } finally {
            for (id in listOf(second.id, first.id, task.id)) sdk { testInquiry.cancel(id) }
            host.inquiry = previous
            service.onDestroy()
        }
    }

    @Test
    @Config(sdk = [30], shadows = [ServiceConnection::class])
    @Suppress("DEPRECATION")
    fun logisticsReaderRestartsInInspectorAndRequiresFreshConsent() {
        val variant = System.getProperty("inquiryTestVariant")
        val hasReader = variant == "automation" || variant == "full"
        assertEquals(hasReader, "logistics" in host.modelClientIds)
        assertEquals(hasReader, "logistics-text" in host.modelClientIds)
        val readerName = "io.github.inquirydev.host.LogisticsObservationActivity"
        if (!hasReader) {
            assertTrue(runCatching { Class.forName(readerName) }.exceptionOrNull() is ClassNotFoundException)
            return
        }
        val readerType = Class.forName(readerName).asSubclass(Activity::class.java)
        val service = connectLogistics()
        val records = host.noBackupFilesDir.resolve("tasks")
        val snapshot = host.noBackupFilesDir.resolve("logistics-restart")

        fun showOrders(sensitive: Boolean): AccessibilityWindowInfo {
            val window = AccessibilityWindowInfo.obtain()
            shadowOf(window).apply {
                setId(3)
                setBoundsInScreen(Rect(0, 0, 400, 800))
                setActive(true)
                setFocused(true)
                setType(AccessibilityWindowInfo.TYPE_APPLICATION)
            }
            val root = AccessibilityNodeInfo.obtain().apply {
                packageName = target.packageName
                className = if (sensitive) "android.widget.EditText" else "android.widget.TextView"
                isVisibleToUser = true
                isPassword = sensitive
                text = if (sensitive) "protected-canary" else "Order B24"
                shadowOf(this).setAccessibilityWindowInfo(window)
            }
            shadowOf(window).setRoot(root)
            shadowOf(service).setWindows(listOf(window))
            service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                packageName = target.packageName
                className = target.className
                ReflectionHelpers.setField(this, "mSourceWindowId", 3)
            })
            return window
        }

        fun prepareRead(activity: Activity, task: TaskHandle, sensitive: Boolean): View {
            await("Host requests a read") { dialogHas("Prepare read") }
            dialogLabel("Prepare read").performClick()
            await("Reader awaits Logistics") { service.serviceInfo.eventTypes != 0 }
            inquiry.tools.hostUi.detach(activity)
            val window = showOrders(sensitive)
            fun choice(text: String) = overlayLabel(service, window, task, activity, text)
            if (sensitive) touchOverlay(choice("Grant for this task"))
            touchOverlay(choice("Order list"))
            return choice("Approve one read")
        }

        try {
            val id = Robolectric.buildActivity(readerType).setup().use { reader ->
                reader.get().tap("Read logistics screen")
                await("Demo requests takeover") { dialogHas("Prepare read") }
                val saved = sdk { inquiry.unfinished() }
                assertEquals("Inspector must see the reader Task", 1, saved.size)
                val tools = if (variant == "full") setOf("read_logistics_screen", "capture_logistics_screen")
                    else setOf("read_logistics_screen")
                assertEquals(tools, saved.single().request.integrations)
                assertEquals(tools.associateWith { target.packageName }, saved.single().request.targetApps)
                val task = checkNotNull(sdk { inquiry.get(saved.single().id) })
                reader.recreate()
                await("Reader reattaches") {
                    reader.get().buttons("Cancel read").single().isEnabled && reader.get().labels().any { task.id in it }
                }
                assertEquals(listOf(task.id), sdk { inquiry.unfinished().map { it.id } })
                touchOverlay(prepareRead(reader.get(), task, sensitive = true))
                await("Sensitive screen handed to User") {
                    task.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen
                }
                task.id
            }
            assertEquals(HostUiKind.SensitiveScreen, sdk { inquiry.record(id)?.pendingHostUi?.kind })
            // Freeze the waiting store, release the process-wide queue, and rebuild from that snapshot.
            assertTrue(records.copyRecursively(snapshot))
            val original = checkNotNull(sdk { inquiry.get(id) })
            assertTrue(sdk { inquiry.cancel(id) })
            assertEquals(TaskResult.Cancelled, sdk { original.awaitResult() })
            assertTrue(snapshot.copyRecursively(records, overwrite = true))
            host.onCreate()
            val parked = checkNotNull(sdk { inquiry.get(id) })
            assertTrue(parked.state.value.isInterrupted)
            assertFalse(parked.state.value.toString().contains("protected-canary"))
            openInspector().use { inspector ->
                val screen = inspector.get()
                await("Saved reader Task listed") { screen.has("Interrupted") }
                screen.tap("Inspect Task")
                await("Inspector offers explicit resume") { screen.has("Resume Task") }
                assertEquals(listOf(id), sdk { inquiry.awaitingResume().map { it.id } })
                assertEquals(0, service.serviceInfo.eventTypes)
                screen.tap("Resume Task")
                confirm(AlertDialog.BUTTON_POSITIVE)
                await("Only the User may continue") { screen.has("Waiting for sensitive screen handoff") }
                val resumed = checkNotNull(sdk { inquiry.get(id) })
                assertEquals(HostUiKind.SensitiveScreen, resumed.state.value.pendingHostUi?.kind)
                assertEquals(0, service.serviceInfo.eventTypes)
                screen.tap("Continue in Host")
                val intent = shadowOf(screen).nextStartedActivity
                assertEquals(id, intent.getStringExtra(INSPECTOR_TASK_ID))
                Robolectric.buildActivity(MainActivity::class.java, intent).setup().use { main ->
                    await("SDK handoff prompt") { dialogHas("Sensitive screen") }
                    shadowOf(service).setWindows(emptyList())
                    dialogLabel("Continue").performClick()
                    inquiry.tools.hostUi.detach(main.get())
                    await("Continue waits for Logistics") { service.serviceInfo.eventTypes != 0 }
                    showOrders(sensitive = false)
                    await("Logistics is checked") { service.serviceInfo.eventTypes == 0 }
                    inquiry.tools.hostUi.attach(main.get())
                    val approval = prepareRead(main.get(), resumed, sensitive = false)
                    assertNull(resumed.state.value.result)
                    assertFalse(resumed.state.value.toString().contains("Order B24"))
                    touchOverlay(approval)
                    await("Fresh read completed") { resumed.state.value.result != null }
                    val result = resumed.state.value.result as TaskResult.Completed
                    assertTrue(result.text.contains("Order B24"))
                    assertFalse(sdk { inquiry.record(id) }.toString().contains("protected-canary"))
                }
            }
        } finally {
            sdk { inquiry.unfinished().forEach { inquiry.cancel(it.id) } }
            service.onDestroy()
        }
    }

    private fun overlayLabel(
        service: AccessibilityService,
        window: AccessibilityWindowInfo,
        task: TaskHandle,
        activity: Activity,
        text: String,
    ): TextView {
        fun panels(): List<View> {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val global = type.getMethod("getInstance").invoke(null)
            return ReflectionHelpers.getField<List<View>>(global, "mViews").filter {
                (it.layoutParams as? WindowManager.LayoutParams)?.type ==
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            }
        }
        var match: TextView? = null
        await("SDK overlay shows $text") {
            val panels = panels()
            if (task.state.value.pendingHostUi?.kind == HostUiKind.UiOperationPaused || task.state.value.result != null) {
                inquiry.tools.hostUi.attach(activity)
                await("SDK pause diagnostic") { dialogHas("Screen reading paused") }
                error("Logistics left the overlay while waiting for $text: ${dialogLabels().map { it.text }.toList()}")
            }
            for (panel in panels) {
                val params = panel.layoutParams as WindowManager.LayoutParams
                if (panel.isLayoutRequested) {
                    panel.measure(View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(params.height, View.MeasureSpec.EXACTLY))
                    panel.layout(0, 0, params.width, params.height)
                }
            }
            shadowOf(service).setWindows(listOf(window) + panels.mapIndexed { index, view ->
                val params = view.layoutParams as WindowManager.LayoutParams
                AccessibilityWindowInfo.obtain().also {
                    shadowOf(it).apply {
                        setId(20 + index)
                        setType(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)
                        setLayer(20 + index)
                        setTitle(params.title)
                        setBoundsInScreen(Rect(params.x, params.y, params.x + params.width, params.y + params.height))
                    }
                }
            })
            match = panels.asSequence().flatMap { it.descendants() }.filterIsInstance<TextView>()
                .firstOrNull { it.text == text && it.width > 0 }
            match != null
        }
        return checkNotNull(match)
    }

    @Implements(AccessibilityService::class)
    class ServiceConnection : ShadowAccessibilityService() {
        private var info = AccessibilityServiceInfo()

        @Implementation
        fun getServiceInfo(): AccessibilityServiceInfo = info

        @Implementation
        fun setServiceInfo(value: AccessibilityServiceInfo) { info = value }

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

    private fun dialogLabels() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
        ?.window?.decorView?.descendants()?.filterIsInstance<TextView>().orEmpty()

    private fun dialogHas(text: String) = dialogLabels().any { it.text == text }

    private fun dialogLabel(text: String) = dialogLabels().single { it.text == text }

    private fun touchOverlay(view: View) {
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now, action, view.width / 2f, view.height / 2f, 0)
            try {
                view.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
    }

    @Test
    fun taskRecordStreamsTextAndLinksAResultToItsTraceWithoutDependingOnRetention() {
        val release = CompletableDeferred<Unit>()
        val demo = inquiry
        val controlled = Inquiry(mapOf(SCRIPTED to {
            ToolModelClient { _, emit ->
                emit(ModelOutput.Text("Offline reply: "))
                release.await()
                emit(ModelOutput.Text("Friday notes"))
                TokenUsage(2, 4)
            }
        }), host.cacheDir.resolve("inspector-stream"))
        host.inquiry = controlled
        val streaming = controlled.submit(TaskRequest("Friday notes", SCRIPTED))
        try {
            openInspector().use { screen ->
                val activity = screen.get()
                await("Live Task listed") { activity.buttons("Inspect Task").isNotEmpty() }
                activity.tap("Inspect Task")
                await("Model stream") { activity.has("Offline reply: ") && activity.has("Running") }
                assertNull(streaming.state.value.result)
                release.complete(Unit)
                await("Model result") { activity.has("Offline reply: Friday notes") && activity.has("Completed") }
                assertTrue(activity.has("2 input · 4 output tokens"))
            }
        } finally {
            release.complete(Unit)
            sdk { controlled.cancel(streaming.id) }
            host.inquiry = demo
        }
        val search = inquiry.submit(TaskRequest(FIND_MEETINGS, SCRIPTED))
        await("Host tool result") { search.state.value.result is TaskResult.Completed }
        val key = sdk { inquiry.traces.get(search.id) }!!.callKey("notes-1")
        openInspector(search.id).use { screen ->
            fun view() = screen.get()
            await("Completed Task is available from Host") { view().buttons("Inspect Task").isNotEmpty() }
            view().tap("Inspect Task")
            await("Recorded tool result") { view().has("Result returned · Full") && view().has("Trace this call") }
            assertTrue(view().has("Step 1  ·  Call $key"))
            assertTrue(view().labels().any { it.startsWith("Elapsed  ") && it.endsWith("ms") })
            view().capture("04-tool-result", "Tool calls & results")
            view().tap("Trace this call")
            await("Trace matches the record call key") { view().has("search_notes") && view().has("Step 1  ·  Call $key") }
            assertTrue(view().labels().any { it.startsWith("Span #") && it.endsWith(key) })
            assertFalse(view().has("Model attempt 1 · scripted"))
            view().capture("05-correlated-trace")
            view().tap("Show all spans")
            await("Model and export are available in the full Trace") {
                view().has("Model attempt 1 · scripted") && view().has("Export Standard Trace")
            }
            view().tap("Export Standard Trace")
            val picker = shadowOf(view()).nextStartedActivityForResult.intent
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, picker.action)
            assertEquals("application/json", picker.type)
            assertEquals("inquiry-trace-${search.id}.json", picker.getStringExtra(Intent.EXTRA_TITLE))
            val document = host.cacheDir.resolve("inspector-export.json").apply { createNewFile() }
            shadowOf(view()).receiveResult(picker, Activity.RESULT_OK, Intent().setData(Uri.fromFile(document)))
            await("Standard Trace saved through the document picker") { view().has("Standard Trace saved.") }
            val json = document.readText()
            assertTrue(json.contains(key))
            assertFalse(json.contains("review sketches"))
            assertTrue(sdk { inquiry.traces.delete(search.id) })
            await("Trace can be absent independently") { view().has("Trace unavailable. The Task record is still readable.") }
            assertFalse(view().has("Export Standard Trace"))
            view().tap("Task record")
            await("Task record survives Trace deletion") { view().has("Result returned · Full") }
            assertTrue(view().has("Completed"))
            assertFalse(view().has("Trace this call"))
        }
    }

    @Test
    fun explicitResumePreservesTheUnknownOutcome() {
        // Copy a quiescent SDK store to model opening it after process loss.
        val source = host.noBackupFilesDir.resolve("running-process")
        val invoked = AtomicInteger()
        val model = ToolModelClient { _, emit ->
            emit(ModelOutput.Call(ToolCall("increment", "increment_recovery_counter", "{}")))
            TokenUsage(0, 0)
        }
        val producer = Inquiry(mapOf(RECOVERY to { model }), source)
        producer.tools.register("increment_recovery_counter", "Increment test counter", "{}") {
            invoked.incrementAndGet()
            awaitCancellation()
        }
        val interrupted = producer.submit(TaskRequest("Check the recovery counter", RECOVERY))
        try {
            await("Original tool executed once") { invoked.get() == 1 }
            check(source.copyRecursively(host.noBackupFilesDir.resolve("tasks")))
            // The snapshot represents a fresh process. Release the SDK execution slot
            // held by the fixture before exercising the Host's explicit resume.
            sdk {
                producer.cancel(interrupted.id)
                withTimeout(5_000) { interrupted.awaitResult() }
            }
            openInspector().use { screen ->
                fun view() = screen.get()
                await("Saved Task listed") { view().has("Interrupted") }
                view().tap("Inspect Task")
                await("Task is paused and tool outcome is unknown") { view().has("Interrupted · Outcome unknown") }
                assertTrue(view().has("Resume Task"))
                view().capture("06-interrupted")
                view().tap("Trace timeline")
                await("Interrupted Trace is incomplete") { view().has("Trace incomplete. Use the Task record for recorded results.") }
                view().tap("Task record")
                screen.recreate()
                await("Saved outcome survives recreation") { view().has("Interrupted · Outcome unknown") }
                assertTrue(sdk { inquiry.get(interrupted.id)?.state?.value?.isInterrupted == true })
                assertEquals(0, host.recovery.count.value)
                view().tap("Resume Task")
                confirm(AlertDialog.BUTTON_NEGATIVE)
                assertTrue(sdk { inquiry.awaitingResume().any { it.id == interrupted.id } })
                view().tap("Resume Task")
                confirm(AlertDialog.BUTTON_POSITIVE)
                await("Explicit resume issues a state change") {
                    view().has("Could not save the change. Try again.") || view().has("Completed") || view().has("Failed")
                }
                val outcome = sdk { inquiry.record(interrupted.id)?.result }
                assertTrue("$outcome, visible UI: ${view().labels()}", outcome is TaskResult.Completed)
                await("Inspector shows completion") { view().has("Completed") && !view().has("Resume Task") }
                assertEquals(1, invoked.get())
                assertEquals(0, host.recovery.count.value)
                assertTrue(view().has("Interrupted · Outcome unknown"))
                assertFalse(view().labels().any { it.startsWith("Elapsed") && it.endsWith("(live)") })
                await("Terminal Trace reports recorded duration") {
                    view().labels().any { it.startsWith("Elapsed") && it.endsWith("ms") }
                }
                view().capture("07-resumed")
            }
        } finally {
            sdk { producer.cancel(interrupted.id) }
        }
    }

    @Test
    fun screenshotCapabilityAppearsOnlyWhenInstalled() {
        val packages = shadowOf(host.packageManager)
        val service = ServiceInfo().apply {
            packageName = host.packageName
            name = "io.github.inquirydev.ui.ScreenObservationService"
            permission = Manifest.permission.BIND_ACCESSIBILITY_SERVICE
            metaData = Bundle().apply { putString("io.github.inquirydev.ui.distribution", "NON_PLAY") }
        }
        packages.addOrUpdateService(service)
        openInspector().use { screen ->
            val view = screen.get()
            view.tap("Capabilities & approvals")
            assertFalse(view.labels().any { it.startsWith("Checked screenshots  ·  ") })
        }

        service.metaData.putBoolean("io.github.inquirydev.ui.screenshot", true)
        packages.addOrUpdateService(service)
        openInspector().use { screen ->
            val view = screen.get()
            view.tap("Capabilities & approvals")
            assertTrue(view.has("Inquiry Logistics Reader  ·  Disabled"))
            assertTrue(view.has("Checked screenshots  ·  Enable Inquiry Screen Reader."))
        }
    }

    @Test
    fun capabilitiesAndRememberedApprovalReflectPublicAuthorizationState() {
        val edit = inquiry.submit(TaskRequest("Reschedule the December 10 note", EDIT_DEMO))
        await("Approval prompt recorded") { edit.state.value.pendingApproval != null }
        openInspector().use { screen ->
            fun view() = screen.get()
            await("Waiting for an approval") { view().has("Waiting for approval") }
            view().tap("Inspect Task")
            await("Approval requirement and next step") { view().has("Review the edit_note request in the Host.") }
            assertTrue(view().has("Continue in Host"))
            val request = requireNotNull(edit.state.value.pendingApproval)
            sdk { edit.respond(request.id, ApprovalDecision.Allow(ApprovalScope.Always)) }
            await("Edit completed with the user's approval") { edit.state.value.result is TaskResult.Completed }
            view().tap("Capabilities & approvals")
            await("Remembered grant listed") { view().has("Always allowed") }
            assertTrue(view().has("Available capabilities"))
            assertTrue(view().labels().any { it.contains("open_document") })
            assertTrue(view().labels().any { it.contains("share_file") })
            assertEquals(ShareDemo.enabled, view().labels().any { it.contains("register_sample_pdf") })
            assertEquals(OrderTrackingDemo.enabled, view().labels().any { it.contains("track_order") })
            assertEquals(PdfDemo.enabled, view().has("Native Host Tool  ·  weekly_pdf"))
            assertEquals(PdfDemo.enabled, view().labels().any { it.contains(WEEKLY_PDF_MODEL) })
            assertFalse(view().has("Enable UI Operation"))
            view().capture("08-approval")
            view().tap("Revoke approval")
            confirm(AlertDialog.BUTTON_POSITIVE)
            await("Grant removed") { view().has("No remembered approvals.") }
            assertTrue(sdk { inquiry.authorizations.list().isEmpty() })
            view().capture("09-revoked")
            val next = inquiry.submit(TaskRequest("Reschedule the December 10 note", EDIT_DEMO))
            try {
                await("Subsequent action requests approval again") { next.state.value.pendingApproval != null }
            } finally {
                sdk { inquiry.cancel(next.id) }
            }
        }
    }

    private fun openInspector(recent: String? = null) =
        Robolectric.buildActivity(TaskInspectorActivity::class.java, Intent(host, TaskInspectorActivity::class.java)
            .putExtra(INSPECTOR_TASK_ID, recent)).setup()

    private fun confirm(which: Int) {
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        assertTrue(dialog.getButton(which).performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun await(reason: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        val looper = shadowOf(Looper.getMainLooper())
        while (!condition() && System.nanoTime() < deadline) {
            looper.idleFor(Duration.ofMillis(40))
            Thread.sleep(12)
        }
        assertTrue(reason, condition())
    }

    private fun <T> sdk(block: suspend () -> T): T {
        // SDK calls can wait for a mutation whose continuation is on Android Main.
        val pending = CoroutineScope(Dispatchers.Default).async { withTimeout(5_000) { block() } }
        await("SDK request completed") { pending.isCompleted }
        return runBlocking { pending.await() }
    }

    private fun Activity.labels() = window.decorView.descendants()
        .filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }.toList()

    private fun Activity.has(text: String) = text in labels()
    private fun Activity.buttons(text: String) = window.decorView.descendants()
        .filterIsInstance<Button>().filter { it.isShown && it.text == text }.toList()

    private fun Activity.tap(text: String) {
        assertTrue("Tapped $text", buttons(text).single().performClick())
    }

    private fun Activity.capture(name: String, anchor: String? = null) {
        val directory = System.getenv("INQUIRY_INSPECTOR_FRAMES")?.let(::File) ?: return
        check(directory.isDirectory || directory.mkdirs())
        val surface = findViewById<View>(android.R.id.content)
        val width = 420
        val height = 820
        fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        surface.measure(exactly(width), exactly(height))
        surface.layout(0, 0, width, height)
        if (anchor != null) {
            val body = surface.descendants().filterIsInstance<ScrollView>().single()
            val target = body.descendants().filterIsInstance<TextView>().first { it.text == anchor }
            val targetPosition = IntArray(2).also(target::getLocationInWindow)
            val scrollPosition = IntArray(2).also(body::getLocationInWindow)
            body.scrollTo(0, body.scrollY + targetPosition[1] - scrollPosition[1])
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            surface.draw(Canvas(bitmap))
            directory.resolve("$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }
}

internal fun View.descendants(): Sequence<View> = sequence {
    yield(this@descendants)
    if (this@descendants is ViewGroup) {
        for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
    }
}
