package io.github.inquirydev.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskRequest
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal const val REVIEW_CHANNEL = "reviews"
private const val NOTICE = 1

class ReviewService : Service() {
    private val scope = MainScope()
    private val app get() = application as HostApplication
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private var taskId: String? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (taskId != null) return START_NOT_STICKY
        if (app.review.value != Review.Starting) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            promote()
        } catch (_: RuntimeException) {
            app.review.value = Review.Blocked
            stopSelf()
            return START_NOT_STICKY
        }
        val task = app.inquiry.submit(TaskRequest("Review this week's meetings", REVIEW))
        taskId = task.id
        app.review.value = Review.Running(task.id)
        scope.launch {
            task.observe().collect { event ->
                when (event) {
                    is TaskEvent.QuestionAsked -> askForTitle()
                    is TaskEvent.HostUiRequested -> askForScreen()
                    is TaskEvent.Snapshot -> {
                        if (event.pendingQuestion != null) askForTitle()
                        if (event.pendingHostUi != null) askForScreen()
                    }
                    is TaskEvent.QuestionAnswered ->
                        notifications.notify(NOTICE, notification("Preparing preview", "Tap to see progress or cancel."))
                    else -> Unit
                }
            }
            taskId = null
            app.review.value = Review.Idle
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun askForTitle() {
        notifications.notify(NOTICE, notification("Note review needs a title", "Tap to return to Inquiry and answer."))
    }

    private fun askForScreen() {
        notifications.notify(NOTICE, notification("Summary ready to preview", "Tap to open the preview in Inquiry."))
    }

    private fun promote() {
        notifications.createNotificationChannel(
            NotificationChannel(REVIEW_CHANNEL, "Note reviews", NotificationManager.IMPORTANCE_LOW),
        )
        val notice = notification("Reviewing notes", "Tap to see progress or cancel.")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTICE, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTICE, notice)
        }
    }

    private fun notification(title: String, detail: String): Notification {
        val open = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return Notification.Builder(this, REVIEW_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_agenda)
            .setContentTitle(title)
            .setContentText(detail)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }.build()
    }

    override fun onDestroy() {
        scope.cancel()
        taskId?.let { id ->
            app.review.value = Review.Idle
            val inquiry = app.inquiry
            MainScope().launch { inquiry.cancel(id) }
        }
        super.onDestroy()
    }
}
