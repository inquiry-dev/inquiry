package io.github.inquirydev.nativefixture

import android.app.Activity
import android.os.Looper
import io.github.inquirydev.AnswerResult
import io.github.inquirydev.ApprovalDecision
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.nativebridge.NativeHostTools
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class NativeToolsTest {
    @Test
    fun cAndCppToolsUseTheKotlinRegistryAndApprovalFlow() {
        val fixture = Fixture()
        val echo = fixture.submit("native_echo")
        fixture.approve(echo, "Allow the native echo?", ApprovalScope.Once)
        assertEquals("{\"text\":\"新🙂\"}", completed(echo))

        val denied = fixture.submit("native_worker")
        val initialCall = fixture.consumer.pendingWorker()
        await { denied.state.value.pendingApproval != null }
        val id = checkNotNull(denied.state.value.pendingApproval).id
        assertEquals(AnswerResult.Applied, runBlocking { denied.respond(id, ApprovalDecision.Reject) })
        assertEquals("Rejected", completed(denied))
        assertEquals(initialCall, fixture.consumer.pendingWorker())

        val invalid = fixture.submit("native_worker", "{\"text\":\"unexpected\"}")
        assertEquals("Invalid arguments", completed(invalid))
        assertEquals(initialCall, fixture.consumer.pendingWorker())

        val succeeded = fixture.startWorker()
        fixture.consumer.reportFromWorker(false)
        assertEquals("{\"worker\":true}", completed(succeeded))
        assertEquals(5, fixture.workerReport())

        val failed = fixture.startWorker()
        fixture.consumer.reportFromWorker(true)
        assertEquals("Worker failed", completed(failed))
        assertEquals(5, fixture.workerReport())

        assertTrue(fixture.consumer.removeEcho(fixture.registry))
        assertFalse(fixture.inquiry.tools.remove("native_echo"))
        assertEquals("Tool not found", completed(fixture.submit("native_echo")))
    }

    @Test
    fun aNativeWorkerObservesCancellationAndCannotReportLate() {
        val fixture = Fixture()
        val task = fixture.startWorker()
        assertTrue(runBlocking { fixture.inquiry.cancel(task.id) })
        await { task.state.value.result == TaskResult.Cancelled }
        fixture.consumer.reportFromWorker(false)
        assertEquals(3, fixture.workerReport())
        assertEquals(TaskResult.Cancelled, task.state.value.result)
    }

    @Test
    fun hostUiWaitDeliversOnlyTheReturnedMainThreadActivity() {
        val fixture = Fixture()
        val callbacks = fixture.consumer.uiCallbacks()
        val releases = fixture.consumer.uiReleases()
        Robolectric.buildActivity(NativeActivity::class.java).setup().use { old ->
            fixture.inquiry.tools.hostUi.attach(old.get())
            fixture.inquiry.tools.hostUi.detach(old.get())
            old.pause().stop()
            val task = fixture.submit("native_ui")
            await { task.state.value.pendingHostUi != null }
            assertEquals(task.state.value.pendingHostUi, runBlocking { fixture.inquiry.record(task.id)?.pendingHostUi })
            Thread.sleep(900)
            assertNull(task.state.value.result)
            assertEquals(callbacks, fixture.consumer.uiCallbacks())

            Robolectric.buildActivity(NativeActivity::class.java).setup().use { current ->
                current.get().expectedActivity = true
                fixture.inquiry.tools.hostUi.attach(current.get())
                assertEquals("\"Activity callback returned\"", completed(task))
                assertEquals(callbacks + 1, fixture.consumer.uiCallbacks())
                assertEquals(releases + 1, fixture.consumer.uiReleases())
                assertNull(task.state.value.pendingHostUi)
                fixture.inquiry.tools.hostUi.detach(current.get())
            }
        }
    }

    @Test
    fun cancellationDiscardsAnAcceptedHostUiRequestAndReleasesItsData() {
        val fixture = Fixture()
        val callbacks = fixture.consumer.uiCallbacks()
        val releases = fixture.consumer.uiReleases()
        val task = fixture.submit("native_ui")
        await { task.state.value.pendingHostUi != null }
        assertTrue(runBlocking { fixture.inquiry.cancel(task.id) })
        await { task.state.value.result == TaskResult.Cancelled }
        assertNull(task.state.value.pendingHostUi)
        assertEquals(releases + 1, fixture.consumer.uiReleases())
        Robolectric.buildActivity(NativeActivity::class.java).setup().use { screen ->
            fixture.inquiry.tools.hostUi.attach(screen.get())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(callbacks, fixture.consumer.uiCallbacks())
            fixture.inquiry.tools.hostUi.detach(screen.get())
        }
    }

    private class Fixture {
        private val model = ToolModelClient { request, emit ->
            if (request.history.isEmpty()) {
                val (name, arguments) = request.instruction.split("\n", limit = 2)
                check(request.tools.any { it.name == "kotlin_tool" })
                if (name != "native_echo" || request.tools.any { it.name == name }) {
                    check(request.tools.single { it.name == name }.schema.contains("\"type\":\"object\""))
                }
                emit(ModelOutput.Call(ToolCall("call", name, arguments)))
            } else {
                val result = request.history.single().result
                emit(ModelOutput.Text(result.error ?: result.value.toString()))
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("fixture" to { model }))
        val registry = NativeHostTools(inquiry.tools)
        val consumer = Consumer()

        init {
            inquiry.tools.register("kotlin_tool", "Registered in Kotlin", "{}") { null }
            assertTrue(consumer.registerTools(registry))
        }

        fun submit(
            name: String,
            arguments: String = when (name) {
                "native_echo" -> "{\"text\":\"新🙂\"}"
                "native_worker" -> "{\"text\":\"prepare\"}"
                else -> "{}"
            },
        ): TaskHandle = inquiry.submit(TaskRequest("$name\n$arguments", "fixture"))

        fun startWorker(): TaskHandle {
            val oldCall = consumer.pendingWorker()
            val worker = submit("native_worker")
            approve(worker, "Allow native worker to prepare?", ApprovalScope.Task)
            await { consumer.pendingWorker() != oldCall }
            return worker
        }

        fun approve(task: TaskHandle, message: String, scope: ApprovalScope) {
            await { task.state.value.pendingApproval != null }
            val pending = checkNotNull(task.state.value.pendingApproval)
            assertEquals(message, pending.message)
            assertEquals(scope, pending.maximum)
            assertEquals(AnswerResult.Applied, runBlocking { task.respond(pending.id, ApprovalDecision.Allow()) })
        }

        fun workerReport(): Int {
            await { consumer.workerReport() != 0 }
            return consumer.workerReport()
        }
    }

    private companion object {
        fun completed(task: TaskHandle): String {
            await { task.state.value.result != null }
            return (task.state.value.result as TaskResult.Completed).text
        }

        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 8_000_000_000L
            while (!condition() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue("Timed out waiting for the native fixture", condition())
        }
    }
}

class NativeActivity : Activity() {
    var expectedActivity = false

    fun probeNativeUi(): Boolean = expectedActivity && Looper.myLooper() == Looper.getMainLooper()
}

private class Consumer {
    init {
        System.loadLibrary("inquiry_consumer")
    }

    external fun registerTools(registry: NativeHostTools): Boolean
    external fun removeEcho(registry: NativeHostTools): Boolean
    external fun pendingWorker(): Long
    external fun reportFromWorker(fail: Boolean)
    external fun workerReport(): Int
    external fun uiCallbacks(): Int
    external fun uiReleases(): Int
}
