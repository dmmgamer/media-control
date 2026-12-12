package com.example.mediacontrol

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.Locale

fun hasNotificationListenerAccess(context: Context): Boolean =
    NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

fun hasPostNotifications(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

fun startControlService(context: Context) {
    ContextCompat.startForegroundService(context, Intent(context, MediaControlService::class.java))
}

fun stopControlService(context: Context) {
    context.stopService(Intent(context, MediaControlService::class.java))
}

fun sendAction(context: Context, action: String, minutes: Int? = null) {
    val intent = Intent(context, MediaControlService::class.java).setAction(action)
    if (minutes != null) {
        intent.putExtra(MediaControlService.EXTRA_MINUTES, minutes)
    }
    ContextCompat.startForegroundService(context, intent)
}

fun formatRemaining(millis: Long): String {
    val totalSeconds = millis / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds)
    }
}
