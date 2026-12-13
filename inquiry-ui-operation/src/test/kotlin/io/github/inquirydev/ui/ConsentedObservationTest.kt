@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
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
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import io.github.inquirydev.HostUiKind
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TargetAppScreenshotReader
import io.github.inquirydev.TargetAppReader
import io.github.inquirydev.ModelScreens
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.TraceDetailReview
import io.github.inquirydev.TraceLevel
import io.github.inquirydev.UiOperationCapability
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, shadows = [ConsentedObservationTest.ServiceConnection::class])
@Suppress("DEPRECATION")
class ConsentedObservationTest {
    @Test fun screenshotAttachmentRequiresAnImageModelAndNeverSurvivesSensitiveHandoff() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val target = installSyntheticTarget(activity)
            val captureName = "capture_fixture"
            val approved = ModelImage("image/png", "Y2hlY2tlZA==")
            val withheld = ModelImage("image/png", "d2l0aGhlbGQ=")
            val reads = AtomicInteger()
            val closed = AtomicInteger()
            val modelResults = AtomicInteger()

            fun model(acceptsImages: Boolean) = object : ToolModelClient {
                override val supportsImages = acceptsImages

                override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
                    if (request.history.isEmpty()) {
                        check(request.tools.any { it.name == captureName } == acceptsImages)
                        if (acceptsImages) emit(ModelOutput.Call(ToolCall("capture", captureName, "{}")))
                        else emit(ModelOutput.Text("Tree only"))
                    } else {
                        check(request.images == listOf(approved))
                        check(request.history.single().result.value.toString() ==
                            """{"status":"screenshot_observed"}""")
                        modelResults.incrementAndGet()
                        emit(ModelOutput.Text("Checked image received"))
                    }
                    return TokenUsage(1, 1)
                }
            }

            activity.applicationInfo.flags = activity.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
            val inquiry = Inquiry(activity, mapOf("image" to { model(true) }, "text" to { model(false) }),
                File(activity.noBackupFilesDir, "screenshot-test"))
            runBlocking {
                inquiry.traces.configureDetails(activity, TraceLevel.Full, TraceDetailReview { _, candidate -> candidate })
            }
            val fakeReader = object : TargetAppScreenshotReader {
                override fun available() = true
                override suspend fun awaitRead(): suspend () -> CheckedTargetAppScreen = {
                    if (reads.incrementAndGet() == 1) {
                        CheckedTargetAppScreen(buildJsonObject {
                            put("status", "waiting_for_user")
                            put("reason", "verification_code")
                        }, withheld)
                    } else {
                        CheckedTargetAppScreen(buildJsonObject { put("status", "screenshot_observed") }, approved)
                    }
                }

                override fun close() { closed.incrementAndGet() }
            }
            // Exercise core's attachment handling with test data, outside the public installation path.
            TargetAppReader(activity, inquiry.authorizations, captureName, target, fakeReader::available, screenshot = true) {
                checkNotNull(kotlin.coroutines.coroutineContext[ModelScreens])
                    .reader(captureName) { fakeReader }?.awaitRead()
            }.register(inquiry.tools, "Capture fixture")
            inquiry.tools.hostUi.attach(activity)
            fun submit(model: String) = inquiry.submit(TaskRequest("Read the synthetic shipment", model,
                integrations = setOf(captureName), allowedApps = setOf(target.packageName),
                targetApps = mapOf(captureName to target.packageName)))

            val textTask = submit("text")
            await { textTask.state.value.result != null }
            assertEquals("Tree only", (textTask.state.value.result as TaskResult.Completed).text)
            assertEquals(0, reads.get())
            val imageTask = submit("image")
            click("Target App Grant", "Grant access")
            assertEquals(0, reads.get())
            click("Capture visible screen", "Capture once")
            await { imageTask.state.value.pendingHostUi?.kind == HostUiKind.SensitiveScreen }
            assertEquals(0, modelResults.get())
            click("Sensitive screen", "Continue")
            click("Capture visible screen", "Capture once")
            await { imageTask.state.value.result != null }
            assertEquals("Checked image received", (imageTask.state.value.result as TaskResult.Completed).text)
            assertEquals(2, reads.get())
            assertEquals(1, closed.get())
            val record = imageTask.state.value.steps.toString()
            assertFalse(record.contains(approved.base64))
            assertFalse(record.contains(withheld.base64))
            val output = ByteArrayOutputStream()
            assertTrue(runBlocking { inquiry.traces.export(imageTask.id, output, TraceLevel.Full) })
            ZipInputStream(output.toByteArray().inputStream()).use { trace ->
                assertEquals("trace.json", trace.nextEntry.name)
                val exported = trace.readBytes().decodeToString()
                assertFalse(exported.contains(approved.base64))
                assertFalse(exported.contains(withheld.base64))
                assertNull(trace.nextEntry)
            }
        }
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
            } finally {
                service.onDestroy()
            }
        }
    }

    private fun installSyntheticTarget(activity: Activity): ComponentName {
        activity.applicationInfo.nonLocalizedLabel = "Inquiry"
        shadowOf(activity.application).grantPermissions(
            "android.permission.HIDE_OVERLAY_WINDOWS", "android.permission.POST_NOTIFICATIONS")
        val packageId = "test.synthetic.logistics"
        val target = ComponentName(packageId, "$packageId.FixtureActivity")
        val packages = shadowOf(activity.packageManager)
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
    ) {
        val window = AccessibilityWindowInfo.obtain()
        val windowId = 3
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

        val root = node("new_page", "android.widget.LinearLayout").apply {
            extras.putBoolean(UiOperation.PROTECTED_WINDOW_EXTRA, protectedScreen)
        }
        shadowOf(root).addChild(node("fixture_delivered_a17", "android.widget.Button").apply {
            this.text = text
            isEnabled = false
        })
        if (warning != null) {
            shadowOf(root).addChild(node("neutral", "android.widget.TextView").apply { hintText = warning })
        }
        shadowWindow.setRoot(root)
        shadowOf(service).setWindows(listOf(window))
        sendTransition(service, target, windowId)
    }

    private fun sendTransition(service: AccessibilityService, target: ComponentName, windowId: Int) {
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = target.packageName
            className = target.className
            ReflectionHelpers.setField(this, "mSourceWindowId", windowId)
        })
    }

    private fun click(title: String, button: String) {
        fun labels(view: View): List<TextView> = when (view) {
            is TextView -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
            else -> emptyList()
        }
        fun current() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
            ?.window?.decorView?.let(::labels).orEmpty()
        await { current().any { it.text == title } }
        assertTrue(current().single { it.text == button }.performClick())
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 7_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for the consented observation", condition())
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
}
