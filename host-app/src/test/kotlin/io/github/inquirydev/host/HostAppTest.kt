package io.github.inquirydev.host

import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE, application = HostApplication::class)
class HostAppTest {
    @Test
    fun recreatingTheScreenKeepsTheQuestionWaitingUntilTheUserAnswers() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            fun text(id: Int) = controller.get().findViewById<TextView>(id).text.toString()

            val demo = controller.get().findViewById<Button>(R.id.question_demo)
            assertNotNull("The question demo can be started from the screen", demo)
            demo.performClick()
            awaitUi { text(R.id.question) == "Which week should I prepare notes for?" }
            assertEquals("Waiting for answer", text(R.id.progress))
            assertTrue(text(R.id.reply).isEmpty())
            assertTrue(text(R.id.result).isEmpty())

            controller.recreate()
            awaitUi { text(R.id.question) == "Which week should I prepare notes for?" }
            assertEquals("Waiting for answer", text(R.id.progress))
            assertTrue(text(R.id.reply).isEmpty())
            val answer = controller.get().findViewById<EditText>(R.id.answer)
            assertTrue(answer.isEnabled)
            answer.setText("This week")
            controller.get().findViewById<Button>(R.id.send_answer).performClick()
            awaitUi { text(R.id.result).startsWith("Completed") }
            assertEquals("Preparing notes for This week.", text(R.id.reply))
            assertTrue(text(R.id.question).isEmpty())
        }
    }

    @Test
    fun recreatingTheScreenReattachesDuringStreamingAndAfterCompletion() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            fun text(id: Int) = controller.get().findViewById<TextView>(id).text.toString()
            fun submit() = controller.get().findViewById<Button>(R.id.submit)

            controller.get().findViewById<EditText>(R.id.instruction).setText("Hello")
            submit().performClick()
            awaitUi { text(R.id.reply).isNotEmpty() }
            controller.recreate()
            awaitUi { submit().isEnabled }
            assertEquals("Offline reply: Hello", text(R.id.reply))
            assertEquals("Completed · 1 step · 1 input tokens · 3 output tokens", text(R.id.result))

            controller.recreate()
            awaitUi { text(R.id.result).isNotEmpty() }
            assertEquals("Step 1", text(R.id.progress))
            assertEquals("Offline reply: Hello", text(R.id.reply))
            assertTrue(submit().isEnabled)
        }
    }

    @Test
    fun typingAnInstructionStreamsAnOfflineReplyAndCompletes() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val submit = activity.findViewById<Button>(R.id.submit)
            val step = activity.findViewById<TextView>(R.id.progress)
            val reply = activity.findViewById<TextView>(R.id.reply)
            val result = activity.findViewById<TextView>(R.id.result)
            activity.findViewById<EditText>(R.id.instruction).setText("List my ideas")
            submit.performClick()
            assertFalse("The task should be running", submit.isEnabled)

            awaitUi { reply.text.isNotEmpty() }
            assertEquals("Step 1", step.text.toString())
            assertEquals("Offline reply: ", reply.text.toString())
            assertTrue(result.text.isEmpty())

            awaitUi { submit.isEnabled }
            assertEquals("Offline reply: List my ideas", reply.text.toString())
            assertEquals("Completed · 1 step · 3 input tokens · 5 output tokens", result.text.toString())
        }
    }

    private fun awaitUi(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for the screen", condition())
    }
}
