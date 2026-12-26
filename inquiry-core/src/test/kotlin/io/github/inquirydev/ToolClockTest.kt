package io.github.inquirydev

import android.app.Activity
import android.os.Looper
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Tool deadlines run on a clock the test moves, so a loaded machine cannot change the outcome. */
@OptIn(ExperimentalTime::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ToolClockTest {
    private val time = TestTimeSource()

    @Test fun timeSpentWaitingForAScreenIsNotToolTime() = assertEquals("null", runAfterAnHourWithoutAScreen(400))

    @Test fun timeSpentByTheHandlerIsToolTime() = assertEquals("Tool timed out", runAfterAnHourWithoutAScreen(600))

    /** A 500 ms tool waits an hour for a screen, then works for [workMillis]. */
    private fun runAfterAnHourWithoutAScreen(workMillis: Int): String {
        val model = ToolModelClient { request, emit ->
            if (request.history.isEmpty()) emit(ModelOutput.Call(ToolCall("call", "show", "{}")))
            else emit(ModelOutput.Text(request.history.single().result.error ?: "null"))
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { model }))
        inquiry.tools.time = time
        inquiry.tools.register("show", "Show", "{}", timeoutMillis = 500) {
            withHostUi { }
            time += workMillis.milliseconds
            null
        }
        val task = inquiry.submit(TaskRequest("Show", "local"))
        await { task.state.value.pendingHostUi != null }
        time += 1.hours
        Robolectric.buildActivity(Activity::class.java).setup().use { screen ->
            inquiry.tools.hostUi.attach(screen.get())
            await { task.state.value.result != null }
            inquiry.tools.hostUi.detach(screen.get())
        }
        return (task.state.value.result as TaskResult.Completed).text
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for the Task" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }
}
