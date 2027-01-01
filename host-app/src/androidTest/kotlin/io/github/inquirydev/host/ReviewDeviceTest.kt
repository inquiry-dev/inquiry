package io.github.inquirydev.host

import android.app.Notification
import android.app.NotificationManager
import android.widget.Button
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import io.github.inquirydev.TaskResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Install on a clean device with notifications allowed before running this test. */
class ReviewDeviceTest {
    @Test
    fun stoppedActivityCanRejoinAndCancelTheForegroundReview() {
        val app = ApplicationProvider.getApplicationContext<HostApplication>()
        val manager = app.getSystemService(NotificationManager::class.java)
        assertTrue("Allow Inquiry notifications first", manager.areNotificationsEnabled())
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { it.findViewById<Button>(R.id.background_review).performClick() }
            screen.moveToState(Lifecycle.State.CREATED)
            runBlocking {
                withTimeout(30_000) {
                    while (app.inquiry.unfinished().isEmpty()) delay(100)
                    val task = checkNotNull(app.inquiry.get(app.inquiry.unfinished().single().id))
                    try {
                        while (manager.activeNotifications.none {
                                it.notification.extras.getString(Notification.EXTRA_TITLE) == "Note review needs a title"
                            }) delay(100)
                        val question = checkNotNull(app.inquiry.record(task.id)?.pendingQuestion)
                        assertTrue(task.state.value.step >= 2)
                        screen.moveToState(Lifecycle.State.RESUMED)
                        screen.recreate()
                        while (true) {
                            var visible = false
                            screen.onActivity {
                                visible = it.findViewById<TextView>(R.id.question).text.toString() == question.prompt
                                if (visible) it.findViewById<Button>(R.id.cancel_review).performClick()
                            }
                            if (visible) break
                            delay(100)
                        }
                        assertEquals(TaskResult.Cancelled, task.awaitResult())
                        while (manager.activeNotifications.isNotEmpty()) delay(100)
                    } finally {
                        if (task.state.value.result == null) app.inquiry.cancel(task.id)
                    }
                }
            }
        }
    }
}
