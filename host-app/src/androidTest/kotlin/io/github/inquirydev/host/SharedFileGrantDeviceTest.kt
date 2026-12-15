package io.github.inquirydev.host

import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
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

    @Test
    fun theReceivingAppCannotReopenAfterAndroidRevokesItsReadGrant() {
        val host = instrumentation.targetContext
        val asset = "inquiry-sample.pdf"
        assumeTrue("The synthetic PDF is bundled in Core", host.assets.list("").orEmpty().contains(asset))
        val receiver = ComponentName(instrumentation.context.packageName, HandoffReceiver::class.java.name)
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
                assertTrue(preview.text.contains("2b4527e0f9a0e6697616d391f0945ec1a3a414bc5d86cf2665c8f85e9e4cef87"))

                val uri = checkNotNull(sent.get())
                host.revokeUriPermission(receiver.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                click("SHA-256:", receiver.packageName)
                nodeContaining("PDF unavailable", receiver.packageName)
            } finally {
                instrumentation.removeMonitor(monitor)
                sent.get()?.let { host.revokeUriPermission(receiver.packageName, it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                source.delete()
                instrumentation.uiAutomation.performGlobalAction(
                    android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            }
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
}
