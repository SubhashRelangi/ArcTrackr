package com.subhashrelangi.arctrackr.engine.notification

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.subhashrelangi.arctrackr.MainActivity
import com.subhashrelangi.arctrackr.R

/**
 * Explicit outcome states for on-device notification delivery attempts (Phase 1.9.10).
 * Never conflates permission denial or disabled channels with successful posting.
 */
enum class NotificationDeliveryStatus {
    POSTED,
    PERMISSION_DENIED,
    CHANNEL_DISABLED,
    MASTER_DISABLED,
    FAILED
}

/**
 * Centralized helper for posting local on-device notifications with deep-linking intents.
 */
object NotificationDeliveryHelper {

    fun hasNotificationPermission(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val permission = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            )
            return permission == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun isChannelEnabled(context: Context, channelId: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return true
        val channel = mgr.getNotificationChannel(channelId) ?: return true
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun checkDeliveryStatus(context: Context, channelId: String): NotificationDeliveryStatus {
        val prefs = NotificationSettingsRepository.getInstance(context).getPreferences()
        if (!prefs.isNotificationsMasterEnabled) return NotificationDeliveryStatus.MASTER_DISABLED
        if (!hasNotificationPermission(context)) return NotificationDeliveryStatus.PERMISSION_DENIED
        if (!isChannelEnabled(context, channelId)) return NotificationDeliveryStatus.CHANNEL_DISABLED
        return NotificationDeliveryStatus.POSTED // eligible to attempt notify()
    }

    internal fun postNotification(context: Context, id: Int, notification: Notification): Boolean {
        return try {
            NotificationManagerCompat.from(context).notify(id, notification)
            true
        } catch (_: SecurityException) {
            // Access can be revoked between the permission check and notify().
            false
        }
    }

    fun deliverNotification(
        context: Context,
        payload: DailyDigestEvaluator.NotificationPayload
    ): Boolean {
        if (checkDeliveryStatus(context, payload.channelId) != NotificationDeliveryStatus.POSTED) {
            return false
        }

        try {
            NotificationChannelManager.createAllChannels(context)

            val tapIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_NAVIGATE_TO, payload.targetDestination)
                if (payload.openAddExpenseCash) {
                    putExtra(MainActivity.EXTRA_OPEN_ADD_EXPENSE_CASH, true)
                }
            }

            val pendingIntent = PendingIntent.getActivity(
                context,
                payload.notificationId,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, payload.channelId)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(payload.title)
                .setContentText(payload.message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(payload.bigText))
                .setPriority(
                    if (payload.channelId == NotificationChannelManager.CHANNEL_BUDGET_ALERTS)
                        NotificationCompat.PRIORITY_HIGH
                    else
                        NotificationCompat.PRIORITY_DEFAULT
                )
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            return postNotification(context, payload.notificationId, notification)
        } catch (_: Exception) {
            return false
        }
    }
}
