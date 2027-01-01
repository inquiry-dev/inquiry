package io.github.inquirydev.host

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import io.github.inquirydev.FileReadResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.SpanError
import io.github.inquirydev.SpanOperation
import io.github.inquirydev.WaitReason
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.TaskPauseReason
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.withHostUi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
@Config(sdk = [26], manifest = Config.NONE, application = HostApplication::class)
class BackgroundReviewTest {
    @Test
    @Config(sdk = [34])
    fun aTimedOutNetworkReviewLeavesAReturnNoticeUntilTheUserResumesTheSameTask() =
        assertTimedOutReviewResumes(fromInspector = false)

    @Test
    @Config(sdk = [34])
    fun theInspectorResumesTheSameTimedOutReviewThroughItsService() =
        assertTimedOutReviewResumes(fromInspector = true)

    private fun assertTimedOutReviewResumes(fromInspector: Boolean) {
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        val app = screen.get().application as HostApplication
        val shadow = shadowOf(app)
        shadow.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        screen.get().findViewById<Button>(R.id.offline_review).performClick()
        val start = shadow.nextStartedService
        assertEquals(OFFLINE_REVIEW_ACTION, start?.action)
        val service = Robolectric.buildService(ReviewService::class.java, start).create()
        service.get().onStartCommand(start, 0, 1)
        val running = app.review.value as Review.Running
        assertTrue(running.controlledNetwork)
        fun notice(title: String) = manager.activeNotifications.map { it.notification }.singleOrNull {
            it.extras.getString(Notification.EXTRA_TITLE) == title
        }
        val id = running.id
        await { app.inquiry.record(id)?.pendingNetworkWait != null }
        await { notice("Waiting for a connection") != null }
        screen.pause().stop().destroy()
        await { notice("Review paused while offline") != null }
        assertEquals(TaskPauseReason.NetworkTimeout, runBlocking { app.inquiry.record(id)?.pauseReason })
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        service.destroy()
        val paused = checkNotNull(notice("Review paused while offline"))
        assertEquals(0, paused.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue(paused.actions.isNullOrEmpty())
        assertNull(paused.fullScreenIntent)
        assertNull(shadow.nextStartedActivity)

        app.reviewOnline.value = true
        paused.contentIntent.send()
        val open = shadow.nextStartedActivity
        assertEquals(id, open.getStringExtra(REVIEW_TASK_ID))
        Robolectric.buildActivity(MainActivity::class.java, open).setup().use { restored ->
            val resume = restored.get().findViewById<Button>(R.id.resume_review)
            await { resume.isShown }
            assertNull(shadow.nextStartedService)
            assertNull(runBlocking { app.inquiry.record(id)?.result })
            if (fromInspector) {
                val inspect = Intent(app, TaskInspectorActivity::class.java).putExtra(INSPECTOR_TASK_ID, id)
                Robolectric.buildActivity(TaskInspectorActivity::class.java, inspect).setup().use { controller ->
                    fun button(text: String) = controller.get().window.decorView.descendants().filterIsInstance<Button>()
                        .firstOrNull { it.text == text }
                    await { button("Inspect Task") != null }
                    checkNotNull(button("Inspect Task")).performClick()
                    await { button("Resume Task") != null }
                    controller.recreate()
                    await { button("Resume Task") != null }
                    assertNull(shadow.nextStartedService)
                    checkNotNull(button("Resume Task")).performClick()
                    val confirmation = ShadowDialog.getLatestDialog() as AlertDialog
                    confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    await { app.review.value == Review.Starting }
                }
            } else {
                resume.performClick()
            }
            val explicit = shadow.nextStartedService
            assertEquals(id, explicit?.getStringExtra(REVIEW_TASK_ID))
            val resumed = Robolectric.buildService(ReviewService::class.java, explicit).create()
            resumed.get().onStartCommand(explicit, 0, 2)
            try {
                await { app.inquiry.record(id)?.result != null || app.review.value == Review.Blocked }
                val record = runBlocking { checkNotNull(app.inquiry.record(id)) }
                assertTrue("Expected the saved review to complete, got ${record.result}", record.result is TaskResult.Completed)
                assertEquals("The simulated network review finished.", (record.result as TaskResult.Completed).text)
                assertTrue(runBlocking { app.inquiry.unfinished().isEmpty() })
                await { shadowOf(resumed.get()).isStoppedBySelf }
                assertEquals(emptyList<Any>(), manager.activeNotifications.map { it.notification })
            } finally {
                resumed.destroy()
            }
        }
    }

    @Test
    fun fileBackedToolWaitsForAScreenAndKeepsItsTraceAndDeadlines() {
        val model = ToolModelClient { request, emit ->
            if (request.history.isEmpty()) {
                val tool = if (request.instruction == "Slow") "focus_slow" else "focus"
                emit(ModelOutput.Call(ToolCall("preview", tool, "{}")))
            } else {
                emit(ModelOutput.Text(request.history.single().result.error ?: "Done"))
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { model }))
        val callbacks = mutableListOf<android.app.Activity>()
        inquiry.tools.register("focus", "Show preview", "{}") {
            val files = inquiry.tools.files()
            withHostUi {
                check(Looper.myLooper() == Looper.getMainLooper())
                callbacks.add(it)
                inquiry.tools.hostUi.detach(it)
            }
            files.create("preview.txt", "text/plain") { it.write(42) }
            null
        }
        inquiry.tools.register("focus_slow", "Slow preview", "{}", timeoutMillis = 500) {
            inquiry.tools.files()
            withHostUi { }
            awaitCancellation()
        }
        val request = TaskRequest("Show", "local")
        val submitted = mutableListOf<TaskHandle>()
        fun submit(next: TaskRequest) = inquiry.submit(next).also(submitted::add)
        try {
            val first = submit(request)
            await { first.state.value.pendingHostUi != null }
            val queued = submit(request.copy(limits = TaskLimits(totalTimeoutMillis = 900)))
            shadowOf(Looper.getMainLooper()).idle()
            Robolectric.buildActivity(MainActivity::class.java).setup().use { screen ->
                inquiry.tools.hostUi.attach(screen.get())
                await { first.state.value.result != null }
                assertEquals("Done", (first.state.value.result as TaskResult.Completed).text)
                assertEquals(listOf(screen.get()), callbacks)
                val ref = (first.state.value.result as TaskResult.Completed).fileIds.single()
                val opened = runBlocking { inquiry.conversations.files(first.conversationId).openRead(ref) }
                assertEquals(42, (opened as FileReadResult.Opened).stream.use { it.read() })
                val firstTrace = runBlocking { inquiry.traces.get(first.id)!! }
                assertEquals(listOf(WaitReason.HostUi), firstTrace.spans.mapNotNull { it.waitReason })
                await { queued.state.value.result != null }
                assertEquals(TaskResult.LimitReached, queued.state.value.result)
                assertNull(queued.state.value.pendingHostUi)
                val last = submit(request)
                await { last.state.value.pendingHostUi != null }
                assertTrue(runBlocking { inquiry.cancel(last.id) })
                await { last.state.value.result == TaskResult.Cancelled }
                assertNull(last.state.value.pendingHostUi)
                inquiry.tools.hostUi.attach(screen.get())
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, callbacks.size)
                val slow = submit(request.copy(instruction = "Slow"))
                await { slow.state.value.result != null }
                assertEquals("Tool timed out", (slow.state.value.result as TaskResult.Completed).text)
                val slowTrace = runBlocking { inquiry.traces.get(slow.id)!! }
                assertEquals(SpanError.ToolTimeout, slowTrace.spans.single { it.operation == SpanOperation.Tool }.error)
                inquiry.tools.hostUi.detach(screen.get())
            }
        } finally {
            // A Task left waiting here would hold the process-wide execution slot for later tests.
            submitted.forEach { task ->
                await {
                    inquiry.cancel(task.id)
                    task.state.value.result != null
                }
            }
        }
    }

    @Test
    @Config(sdk = [34])
    fun blockedNotificationsDoNotLeaveAnInvisibleReviewRunning() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { screen ->
            val app = shadowOf(screen.get().application)
            app.denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
            val start = screen.get().findViewById<Button>(R.id.background_review)
            start.performClick()
            assertNull("Wait until the user can see the return notification", app.nextStartedService)
            assertTrue(screen.get().findViewById<TextView>(R.id.progress).text.contains("notifications"))
            app.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
            start.performClick()
            assertNotNull(app.nextStartedService)
        }
    }

    @Test
    fun cancelWhileWaitingWithoutAnAnswer() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { screen ->
            val app = screen.get().application as HostApplication
            screen.get().findViewById<Button>(R.id.background_review).performClick()
            val intent = shadowOf(app).nextStartedService
            val service = Robolectric.buildService(ReviewService::class.java, intent).create()
            service.get().onStartCommand(intent, 0, 1)
            await { screen.get().findViewById<TextView>(R.id.question).isShown }
            val id = runBlocking { app.inquiry.unfinished().single().id }
            val cancel = screen.get().findViewById<Button>(R.id.cancel_review)
            assertNotNull("Cancel is available throughout the wait", cancel)
            cancel.performClick()
            await { screen.get().findViewById<TextView>(R.id.result).text.toString() == "Cancelled" }
            assertEquals(TaskResult.Cancelled, runBlocking { app.inquiry.record(id)?.result })
            assertTrue(app.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
            service.destroy()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
    fun tapReturnsToTheSavedQuestionWithoutStartingAnotherReview() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val app = controller.get().application as HostApplication
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        controller.get().findViewById<Button>(R.id.background_review).performClick()
        val start = shadowOf(app).nextStartedService
        val service = Robolectric.buildService(ReviewService::class.java, start).create()
        service.get().onStartCommand(start, 0, 1)
        controller.pause().stop()
        await { app.inquiry.unfinished().isNotEmpty() }
        val review = runBlocking { checkNotNull(app.inquiry.get(app.inquiry.unfinished().single().id)) }
        await { review.state.value.pendingQuestion != null || review.state.value.result != null }
        assertNotNull("The review must stop for a title", review.state.value.pendingQuestion)
        val record = runBlocking { app.inquiry.unfinished().single() }
        val question = checkNotNull(record.pendingQuestion)
        val next = app.inquiry.submit(TaskRequest("Later", "scripted"))
        await { app.inquiry.queue().singleOrNull()?.id == next.id }
        fun notification() = manager.activeNotifications.single().notification
        await { notification().extras.getString(Notification.EXTRA_TITLE) == "Note review needs a title" }
        val notice = notification()
        assertEquals("Tap to return to Inquiry and answer.", notice.extras.getString(Notification.EXTRA_TEXT))
        assertTrue(notice.actions.isNullOrEmpty())
        assertNull(notice.fullScreenIntent)
        assertNull(shadowOf(app).nextStartedActivity)
        assertTrue(!controller.get().findViewById<TextView>(R.id.question).isShown)
        controller.destroy()
        notice.contentIntent.send()
        val open = shadowOf(app).nextStartedActivity
        assertEquals(MainActivity::class.java.name, open.component?.className)
        Robolectric.buildActivity(MainActivity::class.java, open).setup().use { screen ->
            fun view(id: Int) = screen.get().findViewById<TextView>(id)
            await { view(R.id.question).isShown && view(R.id.question).text.toString() == question.prompt }
            screen.recreate()
            await { view(R.id.question).isShown && view(R.id.question).text.toString() == question.prompt }
            assertNull(shadowOf(app).nextStartedService)
            assertEquals(question, runBlocking { app.inquiry.record(record.id)?.pendingQuestion })
            assertTrue(next.state.value.isQueued)
            screen.get().findViewById<EditText>(R.id.answer).setText("Planning")
            view(R.id.send_answer).performClick()
            screen.pause().stop()
            await {
                review.state.value.result != null ||
                    notification().extras.getString(Notification.EXTRA_TITLE) == "Summary ready to preview"
            }
            assertNull("A preview must wait for a resumed screen", review.state.value.result)
            val wait = checkNotNull(review.state.value.pendingHostUi)
            assertEquals(wait, runBlocking { app.inquiry.record(review.id)?.pendingHostUi })
            val snapshot = runBlocking { review.observe().first() as TaskEvent.Snapshot }
            assertEquals(wait, snapshot.pendingHostUi)
            val trace = runBlocking { checkNotNull(app.inquiry.traces.get(review.id)) }
            val waits = trace.spans.filter { it.operation == SpanOperation.Wait }
            assertEquals(listOf(WaitReason.Question, WaitReason.HostUi),
                waits.map { it.waitReason })
            assertEquals(trace.callKey(wait.toolCallId), waits.last().toolCallId)
            assertTrue(!trace.toString().contains("Planning"))
            assertTrue(next.state.value.isQueued)
            assertNull(shadowOf(app).nextStartedActivity)
            assertTrue(notification().actions.isNullOrEmpty())
            notification().contentIntent.send()
            screen.newIntent(shadowOf(app).nextStartedActivity)
            screen.restart().start().resume()
            await { view(R.id.result).text.startsWith("Completed") }
            assertTrue(view(R.id.reply).text.contains("Planning"))
            assertTrue(view(R.id.reply).isFocused)
            assertNull(runBlocking { app.inquiry.record(review.id)?.pendingHostUi })
            await { next.state.value.result is TaskResult.Completed && manager.activeNotifications.isEmpty() }
        }
        service.destroy()
    }

    @Test
    fun serviceKeepsTheSameReviewMovingAfterHomeAndEndsOnCancellation() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val app = activity.application as HostApplication
            val manager = app.getSystemService(NotificationManager::class.java)
            activity.findViewById<Button>(R.id.background_review).performClick()
            val start = shadowOf(app).nextStartedService
            val service = Robolectric.buildService(ReviewService::class.java, start).create()
            controller.pause().stop()
            val mode = service.get().onStartCommand(start, 0, 1)
            val notice = manager.activeNotifications.singleOrNull()?.notification
            assertNotNull("Foreground work needs a notification", notice)
            assertEquals(Service.START_NOT_STICKY, mode)
            assertTrue(notice!!.flags and Notification.FLAG_ONGOING_EVENT != 0)
            await { app.inquiry.unfinished().isNotEmpty() }
            val id = runBlocking { app.inquiry.unfinished().single().id }
            val task = runBlocking { checkNotNull(app.inquiry.get(id)) }
            await { (app.inquiry.record(id)?.steps?.size ?: 0) >= 2 || task.state.value.result != null }
            assertNull(task.state.value.result)
            assertEquals(2, runBlocking { app.inquiry.record(id)?.steps?.size })
            assertTrue(runBlocking { app.inquiry.cancel(id) })
            await { task.state.value.result == TaskResult.Cancelled && manager.activeNotifications.isEmpty() }
            assertEquals(TaskResult.Cancelled, runBlocking { app.inquiry.record(id)?.result })
            service.destroy()
        }
    }

    private fun await(check: suspend () -> Boolean) {
        val deadline = System.nanoTime() + 12_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (runBlocking { withTimeoutOrNull(500) { check() } } == true) return
            Thread.sleep(15)
        }
        error("Timed out waiting for the review")
    }

    @Test
    fun onlyAVisibleUserStartRequestsTheService() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val app = shadowOf(activity.application)
            val start = activity.findViewById<Button>(R.id.background_review)
            assertNotNull("The user can start a background review", start)
            controller.pause().stop()
            start.performClick()
            assertNull(app.nextStartedService)
            controller.restart().start().resume()
            start.performClick()
            assertEquals("io.github.inquirydev.host.ReviewService", app.nextStartedService.component?.className)
        }
    }
}
