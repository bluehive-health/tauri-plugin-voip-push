package com.voippush

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONArray
import org.json.JSONObject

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
 *
 * The pending queue is persisted (SharedPreferences, like CallStateStore's
 * call actions) in the same write that marks the tap handled, so a process
 * death between the tap and the webview's drain doesn't lose it.
 *
 * Intent extras are untrusted input (the launcher activity is exported):
 * an FCM tap must carry FCM's own keys, but apps should still validate the
 * data they act on.
 */
object NotificationTaps {

    private const val CHANNEL_ID = "alerts"
    private const val PREFS = "voip_push_notification_taps"
    private const val KEY_HANDLED = "handled_ids"
    private const val KEY_PENDING = "pending"
    /** Same metadata FCM reads for the notifications it draws itself. */
    private const val META_ICON = "com.google.firebase.messaging.default_notification_icon"
    private const val META_COLOR = "com.google.firebase.messaging.default_notification_color"
    private const val MAX_HANDLED_IDS = 50
    private const val MAX_PENDING = 20
    private const val MAX_PENDING_AGE_MS = 24 * 60 * 60 * 1000L

    /** Marks an intent built by [showForeground]; its value is the message id. */
    const val EXTRA_TAP_ID = "com.voippush.NOTIFICATION_TAP_ID"
    /** Set by FCM on every notification-message tap intent. */
    private const val EXTRA_FCM_MESSAGE_ID = "google.message_id"
    /** The sender; FCM also sets it on every notification-message tap intent. */
    private const val EXTRA_FCM_FROM = "from"

    /** Keys FCM adds to tap intents that are not part of the message data. */
    fun isFcmMetadataKey(key: String): Boolean =
        key.startsWith("google.") || key.startsWith("gcm.") ||
            key == "from" || key == "collapse_key" || key == EXTRA_TAP_ID

    /**
     * Record the tap an intent carries and return it, or null when it isn't
     * a notification tap (a normal launch, a deep link, a call-answer launch)
     * or was already handled — e.g. the same launch intent redelivered after
     * the activity is recreated, or relaunched from Recents. Marking it
     * handled and queueing it are one durable write.
     */
    fun recordFromIntent(context: Context, intent: Intent?): NotificationTap? {
        val extras = intent?.extras ?: return null
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
        val id = extras.getString(EXTRA_TAP_ID)
            // FCM's own tap intents carry its message id and the sender; a
            // launcher intent with only app-defined extras is not a tap.
            ?: extras.getString(EXTRA_FCM_MESSAGE_ID)?.takeIf { extras.containsKey(EXTRA_FCM_FROM) }
            ?: return null
        val tap = NotificationTap(id, dataFrom(extras), System.currentTimeMillis())
        return if (markHandledAndEnqueue(context, tap)) tap else null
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

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Remember the tap as handled and queue it, in one commit; false if it
     * was already handled. The queue is capped ([MAX_PENDING], oldest
     * dropped) and entries expire after [MAX_PENDING_AGE_MS].
     */
    @Synchronized
    private fun markHandledAndEnqueue(context: Context, tap: NotificationTap): Boolean {
        val prefs = prefs(context)
        val handled = prefs.getString(KEY_HANDLED, "")!!.split('\n').filter { it.isNotEmpty() }
        if (tap.id in handled) return false
        val queue = readPending(prefs.getString(KEY_PENDING, null)).filter { it.id != tap.id } + tap
        // commit(), not apply(): the process can die right after a tap.
        prefs.edit()
            .putString(KEY_HANDLED, (handled + tap.id).takeLast(MAX_HANDLED_IDS).joinToString("\n"))
            .putString(KEY_PENDING, writePending(queue.takeLast(MAX_PENDING)))
            .commit()
        return true
    }

    /** Read and clear the queue (what dedupes the live event and the drain). */
    @Synchronized
    fun drain(context: Context): List<NotificationTap> {
        val prefs = prefs(context)
        val out = readPending(prefs.getString(KEY_PENDING, null))
        prefs.edit().remove(KEY_PENDING).commit()
        return out
    }

    private fun readPending(raw: String?): List<NotificationTap> {
        if (raw.isNullOrEmpty()) return emptyList()
        val cutoff = System.currentTimeMillis() - MAX_PENDING_AGE_MS
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val json = arr.getJSONObject(i)
                val tappedAt = json.optLong("tappedAt")
                if (tappedAt < cutoff) return@mapNotNull null
                val dataJson = json.optJSONObject("data") ?: JSONObject()
                val data = dataJson.keys().asSequence().associateWith { dataJson.optString(it) }
                NotificationTap(json.getString("id"), data, tappedAt)
            }
        } catch (e: Exception) {
            emptyList() // corrupt entry: drop rather than crash the drain
        }
    }

    private fun writePending(taps: List<NotificationTap>): String {
        val arr = JSONArray()
        for (tap in taps) {
            arr.put(
                JSONObject()
                    .put("id", tap.id)
                    .put("tappedAt", tap.tappedAt)
                    .put("data", JSONObject(tap.data as Map<*, *>)),
            )
        }
        return arr.toString()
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
            .setSmallIcon(smallIcon(context))
            .setContentTitle(notification.title)
            .setContentText(notification.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notification.body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(tapIntent)
        notification.notificationCount?.let { builder.setNumber(it) }
        accentColor(context)?.let { builder.setColor(it) }
        // An explicit tag (or custom collapse key) replaces the earlier banner,
        // e.g. an "acknowledged" follow-up. FCM's default collapse key is the
        // package name, shared by every message, so it must not be a tag or
        // unrelated alerts would replace each other: fall back to the id.
        val tag = notification.tag
            ?: message.collapseKey?.takeIf { it.isNotEmpty() && it != context.packageName }
        manager.notify(tag, if (tag != null) 0 else id.hashCode(), builder.build())
    }

    private fun metaData(context: Context): Bundle? = try {
        context.packageManager
            .getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
            .metaData
    } catch (e: Exception) {
        null
    }

    /**
     * The app's monochrome notification icon, as FCM picks it: the
     * `default_notification_icon` metadata, else the plugin's own. Never the
     * launcher icon — an adaptive icon as a small icon crashes Android 8.0
     * ("Bad notification") and shows as a white square elsewhere.
     */
    private fun smallIcon(context: Context): Int =
        metaData(context)?.getInt(META_ICON, 0)?.takeIf { it != 0 }
            ?: R.drawable.voip_push_ic_notification

    private fun accentColor(context: Context): Int? {
        val res = metaData(context)?.getInt(META_COLOR, 0)?.takeIf { it != 0 } ?: return null
        return try {
            ContextCompat.getColor(context, res)
        } catch (e: Exception) {
            null
        }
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
