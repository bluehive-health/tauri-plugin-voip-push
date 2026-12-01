package com.voippush

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.RemoteMessage

/** One tap on an alert (non-call) push notification. */
data class NotificationTap(
    /** FCM message id — stable per notification, used to dedupe. */
    val id: String,
    /** The message's FCM `data` map. */
    val data: Map<String, String>,
    /** Milliseconds since the Unix epoch. */
    val tappedAt: Long,
)

/**
 * Taps on alert notifications, the Android half of the iOS
 * `UNUserNotificationCenter` delegate in VoipPushPlugin.swift.
 *
 * An alert push is an FCM `notification` message. With the app in the
 * background or killed, Android draws it and a tap launches the app's
 * launcher activity with the message's data (plus FCM's own `google.*`
 * keys) as intent extras. In the foreground FCM hands the message to
 * [VoipPushMessagingService] instead and nothing is drawn, so [showForeground]
 * draws it with a launcher intent that carries the same extras. Either way
 * the tap arrives at the plugin as the activity's launch intent (cold start)
 * or through `onNewIntent` (app already running), and [fromIntent] turns it
 * into a [NotificationTap].
 *
 * Call rings are untouched: they are data-only messages with their own
 * notification and receivers, and never carry these extras.
 */
object NotificationTaps {

    private const val CHANNEL_ID = "alerts"
    private const val PREFS = "voip_push_notification_taps"
    private const val KEY_HANDLED = "handled_ids"
    private const val MAX_HANDLED_IDS = 50
    private const val MAX_PENDING = 20
    private const val MAX_PENDING_AGE_MS = 24 * 60 * 60 * 1000L

    /** Marks an intent built by [showForeground]; its value is the message id. */
    const val EXTRA_TAP_ID = "com.voippush.NOTIFICATION_TAP_ID"
    /** Set by FCM on every notification-message tap intent. */
    private const val EXTRA_FCM_MESSAGE_ID = "google.message_id"

    private val pending = mutableListOf<NotificationTap>()

    /** Keys FCM adds to tap intents that are not part of the message data. */
    fun isFcmMetadataKey(key: String): Boolean =
        key.startsWith("google.") || key.startsWith("gcm.") ||
            key == "from" || key == "collapse_key" || key == EXTRA_TAP_ID

    /**
     * The tap an intent carries, or null when it isn't a notification tap
     * (a normal launch, a deep link, a call-answer launch) or was already
     * handled — e.g. the same launch intent redelivered after the activity
     * is recreated, or relaunched from Recents.
     */
    fun fromIntent(context: Context, intent: Intent?): NotificationTap? {
        val extras = intent?.extras ?: return null
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
        val id = extras.getString(EXTRA_TAP_ID) ?: extras.getString(EXTRA_FCM_MESSAGE_ID)
            ?: return null
        if (!markHandled(context, id)) return null
        return NotificationTap(id, dataFrom(extras), System.currentTimeMillis())
    }

    private fun dataFrom(extras: Bundle): Map<String, String> {
        val data = mutableMapOf<String, String>()
        for (key in extras.keySet()) {
            if (isFcmMetadataKey(key)) continue
            @Suppress("DEPRECATION")
            when (val value = extras.get(key)) {
                is String -> data[key] = value
                is Number, is Boolean -> data[key] = value.toString()
            }
        }
        return data
    }

    /** Remember [id] as handled; false if it already was. */
    @Synchronized
    private fun markHandled(context: Context, id: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val handled = prefs.getString(KEY_HANDLED, "")!!.split('\n').filter { it.isNotEmpty() }
        if (id in handled) return false
        val next = (handled + id).takeLast(MAX_HANDLED_IDS)
        prefs.edit().putString(KEY_HANDLED, next.joinToString("\n")).apply()
        return true
    }

    @Synchronized
    fun enqueue(tap: NotificationTap) {
        prune()
        if (pending.none { it.id == tap.id }) {
            pending.add(tap)
            while (pending.size > MAX_PENDING) pending.removeAt(0)
        }
    }

    @Synchronized
    fun drain(): List<NotificationTap> {
        prune()
        val out = pending.toList()
        pending.clear()
        return out
    }

    private fun prune() {
        val cutoff = System.currentTimeMillis() - MAX_PENDING_AGE_MS
        pending.removeAll { it.tappedAt < cutoff }
    }

    /**
     * Draw an FCM notification message that arrived while the app is in the
     * foreground (Android doesn't), so it can be seen and tapped there too.
     */
    fun showForeground(context: Context, message: RemoteMessage) {
        val notification = message.notification ?: return
        val id = message.messageId ?: "local-${System.currentTimeMillis()}"
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        for ((key, value) in message.data) launch.putExtra(key, value)
        launch.putExtra(EXTRA_TAP_ID, id)
        val tapIntent = PendingIntent.getActivity(
            context,
            id.hashCode(),
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(context, manager)
        // Honour the message's channel only if the app created it; posting to
        // a missing channel silently drops the notification on Android 8+.
        val channel = notification.channelId
            ?.takeIf { Build.VERSION.SDK_INT < Build.VERSION_CODES.O || manager.getNotificationChannel(it) != null }
            ?: CHANNEL_ID
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(context.applicationInfo.icon)
            .setContentTitle(notification.title)
            .setContentText(notification.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notification.body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(tapIntent)
        notification.notificationCount?.let { builder.setNumber(it) }
        // Same tag as FCM's collapse key, so a follow-up (e.g. "acknowledged")
        // replaces the earlier banner instead of stacking under it.
        val tag = notification.tag ?: message.collapseKey
        manager.notify(tag, if (tag != null) 0 else id.hashCode(), builder.build())
    }

    private fun ensureChannel(context: Context, manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.voip_push_alerts_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
    }
}
