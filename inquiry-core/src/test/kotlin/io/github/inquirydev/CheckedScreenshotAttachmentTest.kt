@file:OptIn(
    io.github.inquirydev.InternalScreenCaptureApi::class,
    io.github.inquirydev.InternalUiOperationApi::class,
)

package io.github.inquirydev

import android.app.Activity
import android.app.Dialog
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE)
@Suppress("DEPRECATION")
class CheckedScreenshotAttachmentTest {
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
            val traceLevel = if (BuildConfig.DEBUG) TraceLevel.Full else TraceLevel.Standard
            if (traceLevel == TraceLevel.Full) {
                runBlocking {
                    inquiry.traces.configureDetails(activity, traceLevel, TraceDetailReview { _, candidate -> candidate })
                }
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
            assertTrue(runBlocking { inquiry.traces.export(imageTask.id, output, traceLevel) })
            val exported = if (traceLevel == TraceLevel.Full) {
                ZipInputStream(output.toByteArray().inputStream()).use { trace ->
                    assertEquals("trace.json", trace.nextEntry.name)
                    val json = trace.readBytes().decodeToString()
                    assertNull(trace.nextEntry)
                    json
                }
            } else {
                output.toByteArray().decodeToString()
            }
            assertFalse(exported.contains(approved.base64))
            assertFalse(exported.contains(withheld.base64))
        }
    }

    private fun installSyntheticTarget(
        activity: Activity,
        packageId: String = "test.synthetic.logistics",
        activityName: String = "FixtureActivity",
    ): ComponentName {
        activity.applicationInfo.nonLocalizedLabel = "Inquiry"
        shadowOf(activity.application).grantPermissions(
            "android.permission.HIDE_OVERLAY_WINDOWS")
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
        return target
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
        assertTrue("Timed out waiting for the screenshot attachment", condition())
    }
}
