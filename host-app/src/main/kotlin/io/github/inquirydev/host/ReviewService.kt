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
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.TaskPauseReason
import io.github.inquirydev.TaskRequest
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val REVIEW_CHANNEL = "reviews"
internal const val OFFLINE_REVIEW_ACTION = "io.github.inquirydev.host.OFFLINE_REVIEW"
internal const val REVIEW_TASK_ID = "io.github.inquirydev.host.REVIEW_TASK_ID"
internal const val NETWORK_DEMO_WAIT_MILLIS = 5_000L
private const val NOTICE = 1
internal const val PAUSED_NOTICE = 2

class ReviewService : Service() {
    private val scope = MainScope()
    private val app get() = application as HostApplication
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private var taskId: String? = null
    private var starting = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (starting || taskId != null) return START_NOT_STICKY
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
        starting = true
        val resumeId = intent?.getStringExtra(REVIEW_TASK_ID)
        taskId = resumeId
        val simulated = intent?.action == OFFLINE_REVIEW_ACTION || resumeId != null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val task = when {
                resumeId != null -> withContext(Dispatchers.IO) {
                    try {
                        app.inquiry.resume(resumeId)
                    } catch (_: IOException) {
                        null
                    }
                }
                simulated -> {
                    app.reviewOnline.value = false
                    app.inquiry.submit(TaskRequest(
                        "Try offline recovery", NETWORK_REVIEW,
                        limits = TaskLimits(networkWaitTimeoutMillis = NETWORK_DEMO_WAIT_MILLIS),
                    ))
                }
                else -> app.inquiry.submit(TaskRequest("Review this week's meetings", REVIEW))
            }
            starting = false
            if (task == null) {
                taskId = null
                app.review.value = Review.Blocked
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@launch
            }
            taskId = task.id
            if (resumeId != null) notifications.cancel(PAUSED_NOTICE)
            app.review.value = Review.Running(task.id, simulated)
            val end = task.observe().first { event ->
                when (event) {
                    is TaskEvent.QuestionAsked -> askForTitle()
                    is TaskEvent.HostUiRequested -> askForScreen()
                    is TaskEvent.Snapshot -> {
                        if (event.pendingQuestion != null) askForTitle()
                        if (event.pendingHostUi != null) askForScreen()
                        if (event.pendingNetworkWait != null) askForNetwork()
                    }
                    is TaskEvent.NetworkWaiting -> askForNetwork()
                    is TaskEvent.NetworkRestored ->
                        notifications.notify(NOTICE, notification("Reviewing notes", "The connection returned."))
                    is TaskEvent.QuestionAnswered ->
                        notifications.notify(NOTICE, notification("Preparing preview", "Tap to see progress or cancel."))
                    else -> Unit
                }
                event is TaskEvent.Finished || event is TaskEvent.Paused ||
                    event is TaskEvent.Snapshot && event.pauseReason != null
            }
            taskId = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (end is TaskEvent.Paused && end.reason == TaskPauseReason.NetworkTimeout ||
                end is TaskEvent.Snapshot && end.pauseReason == TaskPauseReason.NetworkTimeout
            ) {
                notifications.notify(PAUSED_NOTICE, notification(
                    "Review paused while offline", "Tap to return to Inquiry and resume.",
                    pausedId = task.id,
                ))
                app.review.value = Review.Paused(task.id)
            } else {
                app.review.value = Review.Idle
            }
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

    private fun askForNetwork() {
        notifications.notify(NOTICE, notification("Waiting for a connection", "The review continues if the connection returns in time."))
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

    private fun notification(title: String, detail: String, pausedId: String? = null): Notification {
        val open = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (pausedId != null) open.putExtra(REVIEW_TASK_ID, pausedId)
        return Notification.Builder(this, REVIEW_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_agenda)
            .setContentTitle(title)
            .setContentText(detail)
            .setContentIntent(PendingIntent.getActivity(
                this, if (pausedId == null) NOTICE else PAUSED_NOTICE, open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ))
            .setOnlyAlertOnce(true)
            .setOngoing(pausedId == null)
            .setAutoCancel(pausedId != null)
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
