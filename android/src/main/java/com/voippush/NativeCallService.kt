package com.voippush

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that keeps a native-media call alive: it holds the
 * process in the foreground (phone call + microphone) while the app is
 * backgrounded or the phone is locked, and its ongoing CallStyle
 * notification is the call's surface there (tap to open the app, Hang up).
 * Started from the Answer tap (a user interaction with our notification or
 * full-screen activity), which is what lets it use the microphone from the
 * background. The app declares it in its manifest — see the README.
 */
class NativeCallService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val callId = intent?.getStringExtra(EXTRA_CALL_ID)
        if (callId == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = buildNotification(this, callId, intent.getStringExtra(EXTRA_CALLER).orEmpty())
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, callTypes())
        } catch (e: Exception) {
            // The microphone type needs a while-in-use exemption; keep the call
            // in the foreground without it rather than not at all.
            Log.w(TAG, "call service: microphone type refused, retrying as phone call", e)
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, phoneCallType())
            } catch (e2: Exception) {
                Log.w(TAG, "call service could not enter the foreground", e2)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun callTypes(): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        else -> phoneCallType()
    }

    private fun phoneCallType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        } else {
            0
        }

    companion object {
        private const val TAG = "voip-push"
        private const val CHANNEL_ID = "ongoing_calls"
        private const val NOTIFICATION_ID = 0x5641
        private const val EXTRA_CALL_ID = "call_id"
        private const val EXTRA_CALLER = "caller"

        fun start(context: Context, callId: String, caller: String) {
            val intent = Intent(context, NativeCallService::class.java)
                .putExtra(EXTRA_CALL_ID, callId)
                .putExtra(EXTRA_CALLER, caller)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.w(TAG, "call service could not start", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NativeCallService::class.java))
        }

        private fun buildNotification(
            context: Context,
            callId: String,
            caller: String,
        ): android.app.Notification {
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                manager.getNotificationChannel(CHANNEL_ID) == null
            ) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.voip_push_ongoing_calls_channel),
                        NotificationManager.IMPORTANCE_LOW,
                    ),
                )
            }
            val person = Person.Builder()
                .setName(caller.ifEmpty { context.getString(R.string.voip_push_unknown_caller) })
                .setImportant(true)
                .build()
            val hangUp = PendingIntent.getBroadcast(
                context,
                (IncomingCallNotifier.ACTION_HANG_UP + callId).hashCode(),
                Intent(context, CallActionReceiver::class.java)
                    .setAction(IncomingCallNotifier.ACTION_HANG_UP)
                    .putExtra(IncomingCallNotifier.EXTRA_CALL_ID, callId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.sym_call_outgoing)
                .setContentTitle(context.getString(R.string.voip_push_ongoing_call))
                .setContentText(person.name)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setUsesChronometer(true)
                .setWhen(System.currentTimeMillis())
                .setStyle(NotificationCompat.CallStyle.forOngoingCall(person, hangUp))
                .addPerson(person)
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                builder.setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        callId.hashCode(),
                        it,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            }
            return builder.build()
        }
    }
}
