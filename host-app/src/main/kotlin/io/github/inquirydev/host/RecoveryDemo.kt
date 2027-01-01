package io.github.inquirydev.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow

internal const val RECOVERY = "scripted-recovery"
internal const val OPEN_SAVED_TASKS = "io.github.inquirydev.host.OPEN_SAVED_TASKS"
private const val CHANNEL = "saved-tasks"
private const val NOTICE = 2

internal class RecoveryDemo(private val file: File) {
    val count = MutableStateFlow(if (file.isFile) file.readText().toInt() else 0)

    fun reset() {
        file.delete()
        file.resolveSibling("recovery-counter.tmp").delete()
        count.value = 0
    }

    fun model() = ToolModelClient { request, emit ->
        if (request.history.isEmpty()) {
            emit(ModelOutput.Call(ToolCall("increment", "increment_recovery_counter", "{}")))
        } else {
            check(request.history.single().result.interrupted)
            emit(ModelOutput.Text("The tool was interrupted. Its outcome is unknown. Check the counter below."))
        }
        TokenUsage(0, 0)
    }

    fun register(app: HostApplication) {
        app.inquiry.tools.register(
            "increment_recovery_counter", "Increment the demo counter", "{}", timeoutMillis = 600_000,
        ) {
            val next = count.value + 1
            val pending = file.resolveSibling("recovery-counter.tmp")
            FileOutputStream(pending).use {
                it.write(next.toString().toByteArray())
                it.fd.sync()
            }
            Files.move(pending.toPath(), file.toPath(), ATOMIC_MOVE)
            count.value = next
            awaitCancellation()
        }
    }
}

internal suspend fun HostApplication.refreshRecoveryNotice() {
    val manager = getSystemService(NotificationManager::class.java)
    if (inquiry.awaitingResume().isEmpty()) {
        manager.cancel(NOTICE)
        return
    }
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "Saved Tasks", NotificationManager.IMPORTANCE_DEFAULT))
    if (!manager.areNotificationsEnabled()) return
    val open = Intent(this, MainActivity::class.java).setAction(OPEN_SAVED_TASKS)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    manager.notify(NOTICE, Notification.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.ic_menu_agenda)
        .setContentTitle("Inquiry has saved tasks")
        .setContentText("Tap to review their history before deciding whether to resume.")
        .setContentIntent(PendingIntent.getActivity(this, NOTICE, open, PendingIntent.FLAG_IMMUTABLE))
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setAutoCancel(true)
        .build())
}
