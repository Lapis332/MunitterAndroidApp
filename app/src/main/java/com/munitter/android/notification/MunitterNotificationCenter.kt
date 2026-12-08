package com.munitter.android.notification

import android.annotation.SuppressLint
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.munitter.android.BuildConfig
import com.munitter.android.MainActivity
import org.json.JSONArray

internal data class DeliveredDmNotification(val key: String, val postedAt: Long, val isTextPreview: Boolean)

class MunitterNotificationCenter(context: Context) {
    private val appContext = context.applicationContext
    private val notificationManager = NotificationManagerCompat.from(appContext)
    private val preferences = appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val tapProofs = NotificationTapProofStore(appContext).registry

    init {
        ensureChannel()
    }

    fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED

    fun permissionWasRequested(): Boolean = preferences.getBoolean(PERMISSION_REQUESTED, false)

    fun markPermissionRequested() {
        preferences.edit().putBoolean(PERMISSION_REQUESTED, true).apply()
    }

    @SuppressLint("MissingPermission")
    fun show(
        notification: MunitterNotification,
        alert: Boolean,
        actorAvatar: Bitmap? = null,
    ) {
        if (!hasNotificationPermission() || !notificationManager.areNotificationsEnabled()) return

        val contentIntent = PendingIntent.getActivity(
            appContext,
            NotificationId.from(notification.id),
            buildTapIntent(notification),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(com.munitter.android.R.drawable.ic_notification)
            .setContentTitle(notification.title)
            .setContentText(notification.message)
            .setContentIntent(contentIntent)
            // Reading the DM is the only operation allowed to remove its
            // notification. Foreground/Home transitions must not implicitly
            // acknowledge it through Android's auto-cancel behavior.
            .setAutoCancel(false)
            .setGroup(GROUP_KEY)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
            .setOnlyAlertOnce(true)
            // Each detail card represents one native notification. Only the
            // group summary carries the server's global unread total.
            .setNumber(1)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        applyActorPresentation(builder, notification, actorAvatar)
        if (NotificationTapPolicy.dmIdentity(notification.id) != null) {
            builder.addExtras(Bundle().apply {
                putString(DELIVERED_DM_ID, notification.id)
                if (notification.dmTextPreview && notification.mediaPreviewAllowed && !notification.sensitiveMedia) {
                    putString(DM_TEXT_PREVIEW_ID, notification.id)
                }
            })
        }
        if (!alert) builder.setSilent(true)
        notificationManager.notify(NotificationId.from(notification.id), builder.build())
    }

    @SuppressLint("MissingPermission")
    fun updateSummary(unreadCount: Int, actorAvatar: Bitmap? = null) {
        if (!hasNotificationPermission() || !notificationManager.areNotificationsEnabled()) return
        if (unreadCount <= 0) {
            notificationManager.cancel(SUMMARY_ID)
            return
        }

        val contentIntent = PendingIntent.getActivity(
            appContext,
            SUMMARY_ID,
            buildTapIntent(null),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val summary = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(com.munitter.android.R.drawable.ic_notification)
            .setContentTitle("Munitter")
            .setContentText("未読通知 $unreadCount 件")
            .setContentIntent(contentIntent)
            .setAutoCancel(false)
            .setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .setOnlyAlertOnce(true)
            .setNumber(unreadCount)
            .setSilent(true)
        if (actorAvatar != null) summary.setLargeIcon(actorAvatar)
        notificationManager.notify(SUMMARY_ID, summary.build())
    }

    fun cancel(notificationId: String) {
        notificationManager.cancel(NotificationId.from(notificationId))
        tapProofs.remove(notificationId)
    }

    fun cancelAll() {
        notificationManager.cancelAll()
        tapProofs.clear()
    }

    private fun buildTapIntent(notification: MunitterNotification?): Intent {
        val target = notification?.targetUrl?.takeIf { it.startsWith("/") }
            ?: "/notifications"
        return Intent(appContext, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse(BuildConfig.BASE_URL.trimEnd('/') + target)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_NOTIFICATION_ID, notification?.id)
            if (notification != null) {
                tapProofs.issue(notification.id, data.toString())?.let { putExtra(EXTRA_NOTIFICATION_TAP_PROOF, it) }
            }
        }
    }

    private fun applyActorPresentation(
        builder: NotificationCompat.Builder,
        notification: MunitterNotification,
        actorAvatar: Bitmap?,
    ) {
        if (notification.sensitiveMedia || !notification.mediaPreviewAllowed || actorAvatar == null) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(notification.message))
            return
        }

        builder.setLargeIcon(actorAvatar)
        // Samsung One UI can reduce a MessagingStyle sender avatar to the
        // application small icon in the expanded card. Keep the actor bitmap
        // as the notification large icon and use BigTextStyle so the profile
        // image remains visible on the physical Development device as well.
        builder.setStyle(NotificationCompat.BigTextStyle().bigText(notification.message))
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        // Channel badge state is user-owned after creation; the channel is new in
        // this implementation, so do not overwrite a user's later preference.
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Munitter通知",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "Munitterの未読通知"
                    setShowBadge(true)
                },
            )
        }
    }

    companion object {
        const val CHANNEL_ID = "munitter_notifications"
        const val EXTRA_NOTIFICATION_ID = "munitter.notification.id"
        const val EXTRA_NOTIFICATION_TAP_PROOF = "munitter.notification.tap-proof"
        private const val GROUP_KEY = "munitter.notification.group"
        private const val DELIVERED_DM_ID = "munitter.notification.delivered_dm_id"
        private const val DM_TEXT_PREVIEW_ID = "munitter.notification.dm_text_preview_id"

        internal fun deliveredDmNotifications(context: Context): Map<String, DeliveredDmNotification> {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return emptyMap()
            val delivered = runCatching { manager.activeNotifications }.getOrNull() ?: return emptyMap()
            return delivered.mapNotNull { entry ->
                val extras = entry.notification.extras
                val previewId = extras?.getString(DM_TEXT_PREVIEW_ID)
                // Older previews already carry exact IDs; do not infer an ID from a native hash.
                val id = extras?.getString(DELIVERED_DM_ID) ?: previewId ?: return@mapNotNull null
                if (NotificationTapPolicy.dmIdentity(id) == null || NotificationId.from(id) != entry.id) {
                    return@mapNotNull null
                }
                id to DeliveredDmNotification(entry.key, entry.postTime, previewId == id)
            }.toMap()
        }
        private const val SUMMARY_ID = 0x4D554E
        private const val PREFERENCES = "munitter_notifications"
        private const val PERMISSION_REQUESTED = "notification_permission_requested"
        const val TAG = "MunitterNotifications"
    }
}

private val MunitterNotification.isDirectMessage: Boolean
    get() = notificationType.equals("NewMessage", ignoreCase = true) ||
        notificationType.equals("ImageMessage", ignoreCase = true) ||
        notificationType.equals("dm", ignoreCase = true)
