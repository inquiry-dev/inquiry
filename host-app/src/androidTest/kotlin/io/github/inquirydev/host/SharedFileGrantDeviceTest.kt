package io.github.inquirydev.host

import android.accessibilityservice.AccessibilityService
import android.app.Instrumentation
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SharedFileGrantDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val host = instrumentation.targetContext
    private val receiver = ComponentName(instrumentation.context.packageName, HandoffReceiver::class.java.name)

    @Test
    fun theReceivingAppCannotOpenAgainOnceAndroidEndsItsReadGrant() = withSharedPdf { screen, uri, copy ->
        // FLAG_GRANT_READ_URI_PERMISSION on the launch belongs to the receiving Activity and ends with it.
        // Context.revokeUriPermission(packageName, uri, flags) only removes grantUriPermission() grants.
        openWithoutGrant(screen, uri, "while granted")
        assertTrue(nodeContaining("probe: while granted", receiver.packageName).text.contains(SAMPLE_SHA256))
        back()
        awaitGone("probe: while granted")
        back()
        awaitGone("SHA-256:")
        val receiverUid = host.packageManager.getApplicationInfo(receiver.packageName, 0).uid
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (host.checkUriPermission(uri, 0, receiverUid, Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            assertTrue("The grant outlived the receiving Activity", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(50)
        }

        openWithoutGrant(screen, uri, "after lapse")
        assertTrue(nodeContaining("probe: after lapse", receiver.packageName).text.contains("PDF unavailable"))
        assertTrue("The refusal must not come from expiry or cleanup", copy.isFile)
    }

    @Test
    fun theReceivingAppCannotOpenAgainAfter24HoursWhileItsReadGrantLasts() = withSharedPdf { _, _, copy ->
        assertTrue(copy.setLastModified(System.currentTimeMillis() - 25L * 60 * 60 * 1000))
        click("SHA-256:", receiver.packageName)
        nodeContaining("PDF unavailable", receiver.packageName)
    }

    /** Shares the sample PDF with the receiving app and runs [check] once it has read the copy. */
    private fun withSharedPdf(check: (ActivityScenario<MainActivity>, Uri, File) -> Unit) {
        val asset = "inquiry-sample.pdf"
        assumeTrue("The synthetic PDF is bundled in Core", host.assets.list("").orEmpty().contains(asset))
        assertNotEquals(host.applicationInfo.uid,
            host.packageManager.getApplicationInfo(receiver.packageName, 0).uid)
        val sent = AtomicReference<Uri>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.component == receiver && intent.action == Intent.ACTION_SEND) {
                    val uri = checkNotNull(intent.clipData).getItemAt(0).uri
                    sent.set(uri)
                }
                return null
            }
        }
        instrumentation.addMonitor(monitor)
        val source = host.cacheDir.resolve("grant-test.pdf")
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            try {
                host.assets.open(asset).use { input ->
                    source.outputStream().use { input.copyTo(it) }
                }
                lateinit var id: String
                val model = ToolModelClient { request, emit ->
                    when {
                        request.instruction == "Register a synthetic PDF" -> emit(ModelOutput.Text("Ready"))
                        request.history.isEmpty() -> emit(ModelOutput.Call(
                            ToolCall("share", "share_file", """{"fileId":"$id"}""")))
                        else -> emit(ModelOutput.Text("Finished"))
                    }
                    TokenUsage(1, 1)
                }
                val inquiry = Inquiry(host, mapOf("fixture" to { model }))
                screen.onActivity { inquiry.tools.hostUi.attach(it) }
                val first = inquiry.submit(TaskRequest("Register a synthetic PDF", "fixture"))
                runBlocking {
                    withTimeout(15_000) { first.awaitResult() }
                    id = inquiry.conversations.files(first.conversationId).register(source, "application/pdf").id
                    val followUp = inquiry.followUp(first.id, TaskRequest("Share the synthetic PDF", "fixture",
                        allowedApps = setOf(receiver.packageName),
                        targetApps = mapOf("share_file" to receiver.packageName)))
                    assertTrue(followUp is FollowUpResult.Started)
                }

                click("Grant access")
                click("Switch apps")
                click("Allow once")
                val preview = nodeContaining("SHA-256:", receiver.packageName)
                assertEquals(receiver.packageName, preview.packageName.toString())
                assertTrue(preview.text.contains(SAMPLE_SHA256))

                val uri = checkNotNull(sent.get())
                check(screen, uri, host.noBackupFilesDir.resolve("inquiry-shares").resolve(uri.pathSegments[0]))
            } finally {
                instrumentation.removeMonitor(monitor)
                sent.get()?.let { host.revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                source.delete()
                back()
            }
        }
    }

    /** Starts the receiver again with the same URI but no grant, so only an earlier grant can let it read. */
    private fun openWithoutGrant(screen: ActivityScenario<MainActivity>, uri: Uri, probe: String) {
        screen.onActivity {
            it.startActivity(Intent(Intent.ACTION_SEND).setComponent(receiver).setType("application/pdf")
                .putExtra(Intent.EXTRA_STREAM, uri).putExtra("probe", probe)
                // ClipData without the URI stops Android from adding a read grant for EXTRA_STREAM.
                .apply { clipData = ClipData.newPlainText("", "") })
        }
    }

    private fun back() {
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    private fun awaitGone(text: String) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)
                ?.any { it.isVisibleToUser && it.packageName.toString() == receiver.packageName } != false
        ) {
            assertTrue("Still showing $text", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(50)
        }
    }

    private fun click(text: String, app: String? = null) {
        assertTrue("Could not click $text",
            nodeContaining(text, app).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun nodeContaining(text: String, app: String?): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 15_000
        do {
            val node = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)
                ?.firstOrNull { it.isVisibleToUser && (app == null || it.packageName.toString() == app) }
            if (node != null) return node
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Could not find $text")
    }

    private companion object {
        const val SAMPLE_SHA256 = "2b4527e0f9a0e6697616d391f0945ec1a3a414bc5d86cf2665c8f85e9e4cef87"
    }
}
