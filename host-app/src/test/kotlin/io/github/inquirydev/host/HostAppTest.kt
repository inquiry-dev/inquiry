package io.github.inquirydev.host

import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
            assertFalse(controller.get().findViewById<Button>(R.id.find_meetings).isEnabled)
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
            assertTrue(text(R.id.result).startsWith("Completed · 2 steps"))
            assertTrue(controller.get().findViewById<Button>(R.id.find_meetings).isEnabled)
            assertTrue(text(R.id.question).isEmpty())
        }
    }

    @Test
    fun weeklySummaryAndFollowUpUseTheOriginalMatchesAcrossRecreation() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            fun text(id: Int) = controller.get().findViewById<TextView>(id).text.toString()
            fun button(id: Int) = controller.get().findViewById<Button>(id)
            val summarize = button(R.id.summarize_meetings)
            assertTrue("A weekly summary action is available", summarize != null)
            assertEquals("Summarize this week's meeting notes", summarize.text.toString())
            val originalNotes = (controller.get().application as HostApplication).notes.all()
            summarize.performClick()
            awaitUi { text(R.id.result).isNotEmpty() }
            assertTrue(text(R.id.result), text(R.id.result).startsWith("Completed"))
            val summary = "2 meeting notes this week\n" +
                "2026-12-07 · review sketches\n2026-12-13 · confirm delivery"
            assertEquals(summary, text(R.id.reply))
            assertEquals("Step 2", text(R.id.progress))
            controller.recreate()
            awaitUi { button(R.id.follow_up).isEnabled }
            assertEquals("What was the last meeting about?", text(R.id.follow_up))
            // Add a later match after the summary. A second search would change the answer.
            controller.get().findViewById<EditText>(R.id.note_date).setText("2026-12-13")
            controller.get().findViewById<EditText>(R.id.note_text).setText("New meeting — change destination")
            button(R.id.save_note).performClick()
            button(R.id.follow_up).performClick()
            awaitUi { text(R.id.result).startsWith("Completed · 1 step") }
            val answer = "2026-12-13 · Team meeting — confirm delivery"
            assertEquals(answer, text(R.id.reply))
            controller.recreate()
            awaitUi { text(R.id.result).startsWith("Completed") }
            assertEquals(summary, text(R.id.previous_reply))
            assertEquals(answer, text(R.id.reply))
            System.getenv("INQUIRY_MEETING_PREVIEW")?.let { path ->
                java.io.File(path).writeText(
                    listOf(
                        originalNotes.joinToString("\n") { "${it.date}\t${it.text}" },
                        text(R.id.summarize_meetings), text(R.id.previous_reply),
                        text(R.id.follow_up), text(R.id.reply),
                    ).joinToString("\n\n"),
                )
            }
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

            val matches = reply.text.toString()
            controller.recreate()
            val restored = controller.get()
            val result = restored.findViewById<TextView>(R.id.result)
            awaitUi { result.text.isNotEmpty() }
            assertTrue(result.text.startsWith("Completed · 2 steps"))
            assertEquals("Step 2", restored.findViewById<TextView>(R.id.progress).text.toString())
            assertEquals(matches, restored.findViewById<TextView>(R.id.reply).text.toString())
            assertTrue(restored.findViewById<Button>(R.id.find_meetings).isEnabled)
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
        assertEquals(listOf("edit_note", "search_notes", "ask_user"), requests.first().tools.map { it.name })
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
    fun notesSearchUsesCalendarDatesAtBothTimestampBoundaries() = runBlocking {
        val model = ToolModelClient { request, emit ->
            if (request.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("search", "search_notes",
                    """{"from":"2026-12-07T00:00:00Z","until":"2026-12-14T00:00:00Z","query":"meeting"}""")))
            } else {
                emit(ModelOutput.Text(request.history.single().result.value.toString()))
            }
            TokenUsage(0, 0)
        }
        val inquiry = Inquiry(mapOf("fixture" to { model }))
        Notes().register(inquiry)
        val result = inquiry.submit(TaskRequest("Search the demo week", "fixture")).awaitResult()
        val matches = """[
            {"date":"2026-12-07","text":"Planning meeting — review sketches"},
            {"date":"2026-12-13","text":"Team meeting — confirm delivery"}
        ]"""
        assertEquals(Json.parseToJsonElement(matches),
            Json.parseToJsonElement((result as TaskResult.Completed).text))
    }

    @Test
    fun notesSearchRejectsABoundThatIsNotACalendarDate() = runBlocking {
        val model = ToolModelClient { request, emit ->
            if (request.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("search", "search_notes",
                    """{"from":"last Monday","until":"2026-12-14","query":"meeting"}""")))
            } else {
                emit(ModelOutput.Text(request.history.single().result.error.orEmpty()))
            }
            TokenUsage(0, 0)
        }
        val inquiry = Inquiry(mapOf("fixture" to { model }))
        Notes().register(inquiry)
        val result = inquiry.submit(TaskRequest("Search the demo week", "fixture")).awaitResult()
        assertEquals("Search bounds must be ISO calendar dates or ISO date-times",
            (result as TaskResult.Completed).text)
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
