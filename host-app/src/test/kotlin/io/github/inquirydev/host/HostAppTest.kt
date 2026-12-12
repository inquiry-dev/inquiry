package io.github.inquirydev.host

import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.ToolModelClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun usersCanCreateAndEditNotesAndSearchTheirCurrentText() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val date = activity.findViewById<EditText>(R.id.note_date)
            val text = activity.findViewById<EditText>(R.id.note_text)
            val save = activity.findViewById<Button>(R.id.save_note)
            assertTrue("A note editor is available", date != null && text != null && save != null)
            date.setText("2026-12-09")
            text.setText("Meeting draft")
            save.performClick()
            val notes = activity.findViewById<LinearLayout>(R.id.notes)
            val draft = (0 until notes.childCount).map { notes.getChildAt(it) as Button }
                .single { it.text.contains("Meeting draft") }
            draft.performClick()
            assertEquals("2026-12-09", date.text.toString())
            assertEquals("Meeting draft", text.text.toString())
            text.setText("Meeting with Taylor")
            save.performClick()

            activity.findViewById<Button>(R.id.find_meetings).performClick()
            val reply = activity.findViewById<TextView>(R.id.reply)
            awaitUi { reply.text.contains("Meeting with Taylor") }
            assertFalse(reply.text.contains("draft"))
            assertFalse(reply.text.contains("Previous meeting"))
            assertFalse(reply.text.contains("Next meeting"))
        }
    }

    @Test
    fun scriptedSearchUsesTheRegisteredToolAndOnlyMatchingNotesFromTheDemoWeek() = runBlocking {
        val requests = mutableListOf<ModelRequest>()
        val model = ScriptedModelClient()
        val inquiry = Inquiry(mapOf("script" to {
            ToolModelClient { request, emit ->
                requests += request
                model.generate(request, emit)
            }
        }))
        Notes().register(inquiry)
        val result = inquiry.submit(TaskRequest("Find this week's meeting notes", "script")).awaitResult()
        assertEquals(listOf("search_notes"), requests.first().tools.map { it.name })
        val search = requests.last().history.single()
        assertEquals("search_notes", search.call.name)
        assertEquals(
            Json.parseToJsonElement("""{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}"""),
            Json.parseToJsonElement(search.call.arguments),
        )
        assertTrue(search.result.untrusted)
        val matches = """[
            {"date":"2026-12-07","text":"Planning meeting — review sketches"},
            {"date":"2026-12-13","text":"Team meeting — confirm delivery"}
        ]"""
        assertEquals(Json.parseToJsonElement(matches), search.result.value)
        assertTrue((result as TaskResult.Completed).text.contains("review sketches"))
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
