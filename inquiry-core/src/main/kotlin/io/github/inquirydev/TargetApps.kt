package io.github.inquirydev

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import java.security.MessageDigest
import java.util.Base64

internal fun outsideTargetScope(request: TaskRequest, action: String): Boolean {
    val allowed = request.allowedApps ?: return false
    val selected = request.targetApps[action]
    return allowed.isEmpty() || (selected != null && selected !in allowed)
}

internal fun TaskRequest.permitsIntegration(action: String) =
    action !in disabledHostTools && integrations?.contains(action) != false

@Suppress("DEPRECATION")
internal fun targetCandidates(
    context: Context,
    intent: Intent,
    allowed: Set<String>?,
    selectedPackage: String?,
    locked: UrlTarget?,
): List<UrlCandidate> {
    val selected = locked?.packageName ?: selectedPackage
    val manager = context.packageManager
    val lockedInfo = if (locked == null) null else packageInfo(manager, locked.packageName) ?: return emptyList()
    val scoped = Intent(intent).setPackage(selected)
    return manager.queryIntentActivities(scoped, PackageManager.MATCH_DEFAULT_ONLY).mapNotNull { result ->
        val activity = result.activityInfo ?: return@mapNotNull null
        val app = activity.applicationInfo ?: return@mapNotNull null
        if (activity.packageName == context.packageName ||
            (selected != null && selected != activity.packageName) ||
            allowed?.contains(activity.packageName) == false ||
            !activity.exported || !activity.enabled || !app.enabled ||
            app.flags and ApplicationInfo.FLAG_SUSPENDED != 0 ||
            (activity.permission != null &&
                context.checkSelfPermission(activity.permission) != PackageManager.PERMISSION_GRANTED)
        ) return@mapNotNull null

        val info = lockedInfo ?: packageInfo(manager, activity.packageName) ?: return@mapNotNull null
        targetCandidate(manager, activity, info)?.takeIf { locked == null || locked == it.identity }
    }
}

@Suppress("DEPRECATION")
internal fun packageInfo(manager: PackageManager, packageName: String) = try {
    // Android returns the original signing identity after a verified key rotation.
    manager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
} catch (_: PackageManager.NameNotFoundException) {
    null
}

@Suppress("DEPRECATION")
internal fun targetCandidate(manager: PackageManager, activity: ActivityInfo, info: PackageInfo): UrlCandidate? {
    val app = activity.applicationInfo ?: return null
    val signatures = info.signatures?.takeIf { it.isNotEmpty() } ?: return null
    val digest = MessageDigest.getInstance("SHA-256")
    val signer = signatures.map { Base64.getEncoder().encodeToString(digest.digest(it.toByteArray())) }
        .sorted().joinToString(",")
    return UrlCandidate(
        ComponentName(activity.packageName, activity.name),
        app.loadLabel(manager).toString().replace(untrustedLabelCharacters, " ").trim().take(100),
        "${app.uid}:${info.firstInstallTime}:$signer",
        info.lastUpdateTime,
    )
}

private val untrustedLabelCharacters = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")

internal fun notifyTargetForeground(
    context: Context,
    taskId: String,
    message: String,
    returnTo: ComponentName? = null,
): () -> Unit {
    val returnIntent = returnTo?.let {
        Intent().setComponent(it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    } ?: context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return {}
    val manager = context.getSystemService(NotificationManager::class.java) ?: return {}
    if (!manager.areNotificationsEnabled()) return {}
    val channel = "inquiry-target-app"
    val tag = "inquiry-target-app/$taskId"
    manager.createNotificationChannel(NotificationChannel(channel, "Return to Inquiry", NotificationManager.IMPORTANCE_DEFAULT))
    val pending = PendingIntent.getActivity(context, 0, returnIntent, PendingIntent.FLAG_IMMUTABLE)
    val notification = Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle("Return to ${context.applicationInfo.loadLabel(context.packageManager)}")
        .setContentText(message)
        .setContentIntent(pending)
        .setAutoCancel(true)
        .build()
    try {
        manager.notify(tag, 1, notification)
    } catch (_: SecurityException) {
        // The Host App may lose notification permission while the Task is running.
    }
    return { manager.cancel(tag, 1) }
}
