package com.voippush

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.webkit.WebView
import app.tauri.PermissionState
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.Permission
import app.tauri.annotation.PermissionCallback
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSArray
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import com.google.firebase.messaging.FirebaseMessaging

/**
 * FCM push-token acquisition + native incoming-call bridge — the Android
 * counterpart of ios/Sources/VoipPushPlugin.swift.
 *
 * Token flow: the webview invokes `plugin:voip-push|register_for_push`,
 * which lands here as `registerForPush`: request the POST_NOTIFICATIONS
 * runtime permission (Android 13+; auto-granted below), fetch the FCM
 * registration token, and resolve with `{ token, deviceId, appVersion,
 * platform }`. The app then sends the payload to its own backend to
 * register the device. Mid-session rotations surface via the `fcm_token`
 * plugin event (VoipPushMessagingService.onNewToken).
 *
 * Call flow: VoipPushMessagingService + IncomingCallManager ring the phone
 * natively (Telecom + CallStyle notification). Answer/Decline/End taps are
 * queued durably (CallStateStore) and announced with a `call_action` event;
 * the webview drains the queue via `drainPendingCallActions` — on the live
 * event when it's running, or after its own startup on a cold start —
 * exactly like iOS. `endCall` dismisses the native call when the webview
 * reports it over.
 *
 * Alert-notification taps: a tap on an alert (non-call) push — app in the
 * foreground, background, or cold-launched by the tap — reaches us as the
 * activity's launch intent or via [onNewIntent]. It is queued
 * (NotificationTaps) and announced with a `notification_tap` event; the
 * webview drains it with `drainPendingNotificationTaps`, as with call
 * actions.
 *
 * Requires the consuming app module to have Firebase configured
 * (google-services.json + the Google Services Gradle plugin). Without it,
 * FirebaseMessaging throws and we reject, which the caller can swallow.
 */
@TauriPlugin(
    permissions = [
        Permission(strings = [Manifest.permission.POST_NOTIFICATIONS], alias = "notifications")
    ]
)
class VoipPushPlugin(activity: Activity) : Plugin(activity) {

    /**
     * Process-scoped context for everything that doesn't strictly need the
     * Activity — the static [instance] outlives Activity recreations, so
     * holding the application context avoids pinning a dead Activity's
     * resources.
     */
    private val appContext = activity.applicationContext
    private val hostActivity = activity

    override fun load(webView: WebView) {
        super.load(webView)
        instance = this
        // Cold start: the tap that launched the app is the launch intent.
        handleIntent(hostActivity.intent)
    }

    /** App already running (singleTask/singleTop activity): a tap arrives here. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        NotificationTaps.recordFromIntent(appContext, intent) ?: return
        try {
            // A signal only: the tap's data comes from the drain command,
            // which needs `allow-drain-pending-notification-taps`. Listeners
            // (allowed by `voip-push:minimal`) must not receive push data.
            trigger("notification_tap", JSObject())
        } catch (e: Exception) {
            /* webview not ready — its post-boot drain picks the tap up */
        }
    }

    /**
     * Return (and clear) the queued notification taps. The webview calls
     * this after it boots and on every `notification_tap` event.
     */
    @Command
    fun drainPendingNotificationTaps(invoke: Invoke) {
        val arr = JSArray()
        for (tap in NotificationTaps.drain(appContext)) arr.put(tapToJs(tap))
        invoke.resolve(JSObject().apply { put("taps", arr) })
    }

    private fun tapToJs(tap: NotificationTap): JSObject {
        val data = JSObject()
        for ((key, value) in tap.data) data.put(key, value)
        return JSObject().apply {
            put("id", tap.id)
            put("data", data)
            put("tappedAt", tap.tappedAt)
        }
    }

    @Command
    fun registerForPush(invoke: Invoke) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            getPermissionState("notifications") != PermissionState.GRANTED
        ) {
            requestPermissionForAlias("notifications", invoke, "notificationPermissionCallback")
        } else {
            fetchToken(invoke)
        }
    }

    @PermissionCallback
    fun notificationPermissionCallback(invoke: Invoke) {
        if (getPermissionState("notifications") != PermissionState.GRANTED) {
            invoke.reject("notification permission denied")
            return
        }
        fetchToken(invoke)
    }

    /**
     * Return (and clear) the queued call actions. The webview calls this
     * after it boots on a cold start, and again whenever a `call_action`
     * event fires while it's alive — draining is what dedupes the two paths.
     */
    @Command
    fun drainPendingCallActions(invoke: Invoke) {
        val actions = CallStateStore(appContext).drainActions()
        val arr = JSArray()
        for (action in actions) {
            arr.put(
                JSObject().apply {
                    put("kind", action.kind)
                    put("callId", action.callId)
                    action.joinToken?.let { put("joinToken", it) }
                    action.from?.let { put("from", it) }
                    action.personName?.let { put("personName", it) }
                    action.lineName?.let { put("lineName", it) }
                    if (action.nativeMedia) put("nativeMedia", true)
                    action.context?.let { context ->
                        put("context", JSObject().apply { context.forEach { (k, v) -> put(k, v) } })
                    }
                },
            )
        }
        val result = JSObject()
        result.put("actions", arr)
        invoke.resolve(result)
    }

    /**
     * The webview reports the call is over (hangup, answered in-app, server
     * cancel) — dismiss the native call UI if it's still up.
     */
    @Command
    fun endCall(invoke: Invoke) {
        val args = invoke.parseArgs(EndCallArgs::class.java)
        if (args.callId.isNotEmpty()) {
            IncomingCallManager.endFromSpa(appContext, args.callId)
        }
        invoke.resolve()
    }

    /**
     * Store (or clear, with a null credential) the backend's native-media
     * credential and report whether the app ships a media engine.
     */
    @Command
    fun configureNativeMedia(invoke: Invoke) {
        val args = invoke.parseArgs(ConfigureNativeMediaArgs::class.java)
        NativeMedia.setCredential(appContext, args.credential)
        invoke.resolve(JSObject().put("available", NativeMedia.engine(appContext) != null))
    }

    /** The call the media engine is carrying, if any. */
    @Command
    fun getActiveCall(invoke: Invoke) {
        val result = JSObject()
        IncomingCallManager.activeCall()?.let { result.put("call", it) }
        invoke.resolve(result)
    }

    @Command
    fun setCallMuted(invoke: Invoke) {
        val args = invoke.parseArgs(SetCallMutedArgs::class.java)
        if (IncomingCallManager.setMuted(appContext, args.callId, args.muted)) {
            invoke.resolve()
        } else {
            invoke.reject("no native call ${args.callId}")
        }
    }

    @Command
    fun sendCallDigits(invoke: Invoke) {
        val args = invoke.parseArgs(SendCallDigitsArgs::class.java)
        if (IncomingCallManager.sendDigits(appContext, args.callId, args.digits)) {
            invoke.resolve()
        } else {
            invoke.reject("no native call ${args.callId}")
        }
    }

    @Command
    fun setCallSpeaker(invoke: Invoke) {
        val args = invoke.parseArgs(SetCallSpeakerArgs::class.java)
        if (IncomingCallManager.setSpeaker(appContext, args.callId, args.on)) {
            invoke.resolve()
        } else {
            invoke.reject("no native call ${args.callId}")
        }
    }

    /** A native-media call changed state, mute or speaker. */
    fun emitNativeCall(call: JSObject) {
        try {
            trigger("native_call", call)
        } catch (e: Exception) {
            /* webview not ready — it reads getActiveCall after it boots */
        }
    }

    /** A call action was queued natively — tell a live webview to drain. */
    fun emitCallAction() {
        try {
            trigger("call_action", JSObject())
        } catch (e: Exception) {
            /* webview not ready — the cold-start drain picks the action up */
        }
    }

    /** FCM token rotated mid-session — hand it to the webview so it re-registers. */
    fun emitFcmToken(token: String) {
        try {
            trigger("fcm_token", JSObject().put("token", token))
        } catch (e: Exception) {
            /* webview not ready — the next launch's registerForPush fetches
               the current (rotated) token anyway */
        }
    }

    private fun fetchToken(invoke: Invoke) {
        val messaging = try {
            FirebaseMessaging.getInstance()
        } catch (e: IllegalStateException) {
            // Firebase not configured (no google-services.json yet).
            invoke.reject("firebase not initialized: ${e.message}")
            return
        }
        messaging.token.addOnCompleteListener { task ->
            if (!task.isSuccessful) {
                invoke.reject("failed to get FCM token: ${task.exception?.message}")
                return@addOnCompleteListener
            }
            val result = JSObject()
            result.put("token", task.result)
            result.put("deviceId", stableDeviceId(appContext))
            result.put("appVersion", appVersion())
            result.put("platform", "android")
            invoke.resolve(result)
        }
    }

    private fun appVersion(): String = try {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    companion object {
        /** The live plugin instance, for native→webview events. Set on load. */
        @Volatile
        var instance: VoipPushPlugin? = null

        /** Stable per app-install+signing-key+user; the Android analog of iOS `identifierForVendor`. */
        fun stableDeviceId(context: Context): String =
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
                ?: "unknown"
    }
}

@InvokeArg
class EndCallArgs {
    var callId: String = ""
}

@InvokeArg
class ConfigureNativeMediaArgs {
    var credential: String? = null
}

@InvokeArg
class SetCallMutedArgs {
    var callId: String = ""
    var muted: Boolean = false
}

@InvokeArg
class SendCallDigitsArgs {
    var callId: String = ""
    var digits: String = ""
}

@InvokeArg
class SetCallSpeakerArgs {
    var callId: String = ""
    var on: Boolean = false
}
