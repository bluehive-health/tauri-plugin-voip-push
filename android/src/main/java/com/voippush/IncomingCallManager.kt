package com.voippush

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import app.tauri.plugin.JSObject
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Android incoming-call orchestration — the counterpart of the CallKit
 * half of ios/Sources/VoipPushPlugin.swift. One entry point per lifecycle
 * event; every terminal path funnels through [cleanUp] so the Telecom
 * connection, the notification, the full-screen activity, and the stored
 * ring can never leak independently.
 *
 * Ring presentation is belt-and-braces: we report the call to Telecom
 * (self-managed ConnectionService) so the system knows a call is active,
 * AND post a CallStyle full-screen notification ourselves — self-managed
 * Telecom deliberately delegates incoming-call UI to the app
 * (Connection.onShowIncomingCallUi). If Telecom rejects the call
 * (constraints, disabled account), the notification path still rings.
 *
 * Everything runs on the main thread (FCM callbacks, Telecom callbacks,
 * BroadcastReceivers, and plugin commands all land there), so the
 * connection map needs no locking. Durable state lives in
 * [CallStateStore]; the map only holds live Telecom objects, which cannot
 * outlive the process anyway.
 */
object IncomingCallManager {

    private const val TAG = "voip-push"
    private const val PHONE_ACCOUNT_ID = "voip-push"
    private const val CANCEL_TOMBSTONE_TTL_MS = 60_000L
    private const val ANSWER_CALLBACK_TIMEOUT_MS = 10_000

    /** Live Telecom connections by call id. Main-thread only. */
    private val connections = mutableMapOf<String, VoipConnection>()

    /**
     * Cancels that arrived before their ring (FCM doesn't guarantee
     * ordering), by call id → ms epoch. Main-thread only.
     */
    private val cancelledBeforeRing = mutableMapOf<String, Long>()

    /** Answer callbacks run here — network I/O must stay off the main thread. */
    private val callbackExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /** Local ring-expiry timers (the server should also push a cancel; this is the fallback). */
    private val expiryHandler = Handler(Looper.getMainLooper())
    private val expiryTokens = mutableMapOf<String, Runnable>()

    /** The full-screen ring activity, if one is showing — finished on teardown. */
    var fullScreenActivity: WeakReference<IncomingCallActivity>? = null

    /** A call whose audio the app's media engine carries. Main-thread only. */
    private class NativeMediaCall(val answer: PendingCallAction) {
        var state = "connecting"
        var muted = false
        var speaker = false

        fun toJs(): JSObject = JSObject().apply {
            put("callId", answer.callId)
            put("state", state)
            put("muted", muted)
            put("speaker", speaker)
            answer.from?.let { put("from", it) }
            answer.personName?.let { put("personName", it) }
            answer.lineName?.let { put("lineName", it) }
            answer.joinToken?.let { put("joinToken", it) }
            answer.context?.let { put("context", JSObject().apply { it.forEach { (k, v) -> put(k, v) } }) }
        }
    }

    /** Native-media calls by call id, and answers still waiting for their leg. */
    private val mediaCalls = mutableMapOf<String, NativeMediaCall>()
    private val nativeAnswers = mutableSetOf<String>()
    private val mainHandler = Handler(Looper.getMainLooper())

    // ---------------------------------------------------------------
    // Ring lifecycle
    // ---------------------------------------------------------------

    /** A `call.ring` push arrived. Present the incoming call natively. */
    fun startRing(context: Context, ring: RingPayload) {
        pruneCancelTombstones()
        if (cancelledBeforeRing.containsKey(ring.callId)) {
            Log.i(TAG, "dropping ring for ${ring.callId}: already cancelled")
            return
        }
        val store = CallStateStore(context)
        if (store.getRing(ring.callId) != null) return // duplicate push
        if (ring.isExpired || ring.joinToken.isEmpty()) {
            Log.w(TAG, "dropping unusable ring for ${ring.callId} (expired or tokenless)")
            return
        }
        store.saveRing(ring)

        // Tell Telecom about the call. Self-managed accounts still rely on
        // the app for the actual ring UI, which onShowIncomingCallUi (or
        // the fallback below) provides.
        var telecomAccepted = false
        try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val handle = phoneAccountHandle(context)
            registerPhoneAccount(context, telecom, handle)
            val extras = Bundle().apply {
                putString(VoipConnectionService.EXTRA_CALL_ID, ring.callId)
                if (ring.from.isNotEmpty()) {
                    putParcelable(
                        TelecomManager.EXTRA_INCOMING_CALL_ADDRESS,
                        Uri.fromParts(PhoneAccount.SCHEME_TEL, ring.from, null),
                    )
                }
            }
            telecom.addNewIncomingCall(handle, extras)
            telecomAccepted = true
        } catch (e: Exception) {
            // SecurityException (account disabled), telecom constraints, …
            Log.w(TAG, "telecom addNewIncomingCall failed, notification-only ring", e)
        }
        if (!telecomAccepted) showIncomingCallUi(context, ring.callId)

        // Local expiry fallback: the server pushes a cancel when the ring
        // deadline lapses, but if that push is lost the ring must not stay
        // up forever.
        if (ring.expiresAt > 0) {
            val delay = ring.expiresAt - System.currentTimeMillis()
            val token = Runnable { expire(context.applicationContext, ring.callId) }
            expiryTokens[ring.callId] = token
            expiryHandler.postDelayed(token, delay.coerceAtLeast(0))
        }
    }

    /** Telecom accepted the call and created our Connection for it. */
    fun onConnectionCreated(callId: String, connection: VoipConnection) {
        connections[callId] = connection
    }

    /** Show the ring surface (CallStyle notification + full-screen intent). */
    fun showIncomingCallUi(context: Context, callId: String) {
        val ring = CallStateStore(context).getRing(callId) ?: return
        IncomingCallNotifier.show(context, ring)
    }

    // ---------------------------------------------------------------
    // User actions
    // ---------------------------------------------------------------

    /**
     * User accepted — from the notification button, the full-screen
     * activity, or Telecom (e.g. a paired watch). Queue the `answer`
     * action for the webview and bring the app up so the webview can
     * drain it and join the call.
     */
    fun answer(context: Context, callId: String) {
        val store = CallStateStore(context)
        val ring = store.getRing(callId) ?: return
        if (store.isAnswered(callId)) return // double-tap
        store.markAnswered(callId)
        connections[callId]?.let {
            try {
                it.setActive()
            } catch (e: Exception) {
                Log.w(TAG, "setActive failed", e)
            }
        }
        dismissRingSurfaces(context, callId)
        val credential = NativeMedia.credential(context)
        if (NativeMedia.engine(context) != null && credential != null && ring.answerUrl.isNotEmpty()) {
            // Start the call service now, from the user's tap: it's what
            // lets the engine use the microphone with the app in the background.
            nativeAnswers.add(callId)
            NativeCallService.start(context, callId, ring.callerDisplayName(context))
            answerNatively(context.applicationContext, ring, credential)
            launchApp(context)
            return
        }
        handOffAnswerToWebview(context, ring)
        postAnswerCallback(context, ring)
    }

    private fun answerAction(ring: RingPayload) = PendingCallAction(
        kind = PendingCallAction.KIND_ANSWER,
        callId = ring.callId,
        joinToken = ring.joinToken,
        from = ring.from,
        personName = ring.personName,
        lineName = ring.lineName,
    )

    /** The webview joins this call's audio itself: queue the answer and bring it up. */
    private fun handOffAnswerToWebview(context: Context, ring: RingPayload) {
        CallStateStore(context).enqueueAction(answerAction(ring))
        launchApp(context)
        VoipPushPlugin.instance?.emitCallAction()
    }

    /**
     * Answer with the app's media engine: report the answer, receive a voice
     * token for this device's leg and place it. When the backend offers no
     * native leg (or can't be reached) the answer goes to the webview as
     * before.
     */
    private fun answerNatively(context: Context, ring: RingPayload, credential: String) {
        val callId = ring.callId
        sendAnswerCallback(
            context,
            ring,
            mapOf("media" to "native", "media_token" to credential),
        ) { status, json ->
            nativeAnswers.remove(callId)
            // Ended (hangup, cancel) while the request was in flight.
            if (!CallStateStore(context).isAnswered(callId)) {
                stopCallServiceIfIdle(context)
                return@sendAnswerCallback
            }
            val media = json?.optJSONObject("media")
            val token = media?.optString("token").orEmpty()
            val params = media?.optJSONObject("params")?.toStringMap()
            val engine = NativeMedia.engine(context)
            if (status == 200 && engine != null && token.isNotEmpty() && params != null) {
                val answer = answerAction(ring).copy(
                    nativeMedia = true,
                    context = media?.optJSONObject("context")?.toStringMap(),
                )
                val call = NativeMediaCall(answer)
                mediaCalls[callId] = call
                Log.i(TAG, "native media leg for $callId")
                engine.connect(context, callId, token, params) { id, state, error ->
                    mainHandler.post { onEngineState(context, id, state, error) }
                }
                CallStateStore(context).enqueueAction(answer)
                VoipPushPlugin.instance?.emitCallAction()
                emitNativeCall(call)
            } else if (status in 400..499) {
                // The offer is gone (answered elsewhere, expired, revoked) —
                // the webview could not join it either.
                Log.w(TAG, "native answer for $callId refused: HTTP $status")
                cleanUp(context, callId, DisconnectCause(DisconnectCause.ERROR))
            } else {
                stopCallServiceIfIdle(context)
                handOffAnswerToWebview(context, ring)
            }
        }
    }

    /** State from the media engine. A leg that ends on its own ends the call. */
    private fun onEngineState(context: Context, callId: String, state: String, error: String?) {
        val call = mediaCalls[callId] ?: return
        if (state == "disconnected" || state == "failed") {
            Log.i(TAG, "native media leg for $callId $state${error?.let { ": $it" } ?: ""}")
            mediaCalls.remove(callId)
            call.state = "ended"
            emitNativeCall(call)
            val store = CallStateStore(context)
            store.enqueueAction(PendingCallAction(kind = PendingCallAction.KIND_END, callId = callId))
            val cause = if (state == "failed") DisconnectCause.ERROR else DisconnectCause.REMOTE
            cleanUp(context, callId, DisconnectCause(cause))
            VoipPushPlugin.instance?.emitCallAction()
            return
        }
        call.state = state
        emitNativeCall(call)
    }

    /** The native-media call in progress, as the webview sees it. */
    fun activeCall(): JSObject? = mediaCalls.values.firstOrNull()?.toJs()

    fun setMuted(context: Context, callId: String, muted: Boolean): Boolean {
        val call = mediaCalls[callId] ?: return false
        NativeMedia.engine(context)?.setMuted(callId, muted)
        call.muted = muted
        emitNativeCall(call)
        return true
    }

    fun sendDigits(context: Context, callId: String, digits: String): Boolean {
        if (!mediaCalls.containsKey(callId)) return false
        NativeMedia.engine(context)?.sendDigits(callId, digits)
        return true
    }

    @Suppress("DEPRECATION")
    fun setSpeaker(context: Context, callId: String, on: Boolean): Boolean {
        val call = mediaCalls[callId] ?: return false
        val connection = connections[callId]
        if (connection != null) {
            connection.setAudioRoute(
                if (on) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_WIRED_OR_EARPIECE,
            )
        } else {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.isSpeakerphoneOn = on
        }
        call.speaker = on
        emitNativeCall(call)
        return true
    }

    private fun emitNativeCall(call: NativeMediaCall) {
        VoipPushPlugin.instance?.emitNativeCall(call.toJs())
    }

    private fun stopCallServiceIfIdle(context: Context) {
        if (mediaCalls.isEmpty() && nativeAnswers.isEmpty()) NativeCallService.stop(context)
    }

    private fun JSONObject.toStringMap(): Map<String, String> =
        keys().asSequence().associateWith { optString(it) }

    /** User declined an un-answered ring. */
    fun decline(context: Context, callId: String) {
        val store = CallStateStore(context)
        if (store.getRing(callId) == null) return
        store.enqueueAction(
            PendingCallAction(kind = PendingCallAction.KIND_DECLINE, callId = callId),
        )
        cleanUp(context, callId, DisconnectCause(DisconnectCause.REJECTED))
        VoipPushPlugin.instance?.emitCallAction()
    }

    /**
     * Telecom told us to disconnect (system UI End tap, emergency call
     * pre-emption, watch hangup). An answered call becomes an `end`
     * action (hangup request); an un-answered one is a decline.
     */
    fun telecomDisconnect(context: Context, callId: String) {
        val store = CallStateStore(context)
        if (store.getRing(callId) == null) return
        if (store.isAnswered(callId)) {
            store.enqueueAction(
                PendingCallAction(kind = PendingCallAction.KIND_END, callId = callId),
            )
            cleanUp(context, callId, DisconnectCause(DisconnectCause.LOCAL))
            VoipPushPlugin.instance?.emitCallAction()
        } else {
            decline(context, callId)
        }
    }

    // ---------------------------------------------------------------
    // Non-user teardown
    // ---------------------------------------------------------------

    /**
     * `call.ring_cancel` push: answered elsewhere, caller hung up, or timeout.
     * Also arrives on THIS device right after it answers when the backend
     * fans out a cancel to all the user's devices — ignored then: the webview
     * owns the live call and ends it via `end_call` when it's actually over.
     * Any other reason on an answered call (caller hung up before the
     * webview joined) ends it and queues an `end` action.
     */
    fun cancelRing(context: Context, callId: String, reason: String) {
        pruneCancelTombstones()
        val store = CallStateStore(context)
        val isAnsweredReason = reason.contains("answer")
        if (store.isAnswered(callId)) {
            if (isAnsweredReason) return
            store.enqueueAction(
                PendingCallAction(kind = PendingCallAction.KIND_END, callId = callId),
            )
            cleanUp(context, callId, DisconnectCause(DisconnectCause.REMOTE))
            VoipPushPlugin.instance?.emitCallAction()
            return
        }
        if (store.getRing(callId) == null) {
            cancelledBeforeRing[callId] = System.currentTimeMillis()
        }
        val cause = if (isAnsweredReason) {
            DisconnectCause(DisconnectCause.ANSWERED_ELSEWHERE)
        } else {
            DisconnectCause(DisconnectCause.REMOTE)
        }
        cleanUp(context, callId, cause)
    }

    /** The webview reported the call over (`end_call` command). */
    fun endFromSpa(context: Context, callId: String) {
        cleanUp(context, callId, DisconnectCause(DisconnectCause.LOCAL))
    }

    /** Local expiry timer fired without a server cancel. */
    private fun expire(context: Context, callId: String) {
        val store = CallStateStore(context)
        if (store.getRing(callId) == null || store.isAnswered(callId)) return
        cleanUp(context, callId, DisconnectCause(DisconnectCause.MISSED))
    }

    /**
     * Tear down every ring surface for a call: Telecom connection,
     * notification, full-screen activity, expiry timer, stored ring.
     * Queued-but-undrained actions are deliberately NOT touched — a tap
     * that happened before a cancel raced in must still reach the webview.
     */
    private fun cleanUp(context: Context, callId: String, cause: DisconnectCause) {
        connections.remove(callId)?.let {
            try {
                it.setDisconnected(cause)
                it.destroy()
            } catch (e: Exception) {
                Log.w(TAG, "connection teardown failed", e)
            }
        }
        mediaCalls.remove(callId)?.let { call ->
            NativeMedia.engine(context)?.disconnect(callId)
            call.state = "ended"
            emitNativeCall(call)
        }
        nativeAnswers.remove(callId)
        stopCallServiceIfIdle(context)
        dismissRingSurfaces(context, callId)
        CallStateStore(context).removeRing(callId)
    }

    /** Remove the notification + full-screen activity + expiry timer only. */
    private fun dismissRingSurfaces(context: Context, callId: String) {
        expiryTokens.remove(callId)?.let { expiryHandler.removeCallbacks(it) }
        IncomingCallNotifier.cancel(context, callId)
        fullScreenActivity?.get()?.let {
            if (it.callId == callId) it.finish()
        }
    }

    /** Foreground the Tauri activity so the webview can drain the answer. */
    private fun launchApp(context: Context) {
        try {
            val intent: Intent? =
                context.packageManager.getLaunchIntentForPackage(context.packageName)
            intent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent != null) context.startActivity(intent)
        } catch (e: Exception) {
            // Background-activity-launch restriction — the queued action
            // still drains when the user opens the app (same behavior as
            // an iOS lock-screen answer).
            Log.w(TAG, "could not foreground app after answer", e)
        }
    }

    private fun pruneCancelTombstones() {
        val cutoff = System.currentTimeMillis() - CANCEL_TOMBSTONE_TTL_MS
        cancelledBeforeRing.entries.removeAll { it.value < cutoff }
    }

    /**
     * Tell the server this device answered without waiting for the webview
     * to boot. Fire-and-forget, single attempt. Never logs the URL or the
     * join token.
     */
    private fun postAnswerCallback(context: Context, ring: RingPayload) {
        sendAnswerCallback(context, ring, emptyMap(), null)
    }

    /**
     * POST the answer callback, with [extra] body fields. [completion] runs on
     * the main thread with the HTTP status (0 when the request failed) and
     * the JSON response body.
     */
    private fun sendAnswerCallback(
        context: Context,
        ring: RingPayload,
        extra: Map<String, String>,
        completion: ((Int, JSONObject?) -> Unit)?,
    ) {
        val done: (Int, JSONObject?) -> Unit = { status, json ->
            if (completion != null) mainHandler.post { completion(status, json) }
        }
        if (ring.answerUrl.isEmpty()) return done(0, null)
        val url = try {
            URL(ring.answerUrl)
        } catch (e: Exception) {
            Log.w(TAG, "answer callback for ${ring.callId}: invalid URL")
            return done(0, null)
        }
        if (url.protocol != "https" && url.protocol != "http") return done(0, null)
        val json = JSONObject()
            .put("call_id", ring.callId)
            .put("join_token", ring.joinToken)
            .put("device_id", VoipPushPlugin.stableDeviceId(context))
        for ((key, value) in extra) json.put(key, value)
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val callId = ring.callId
        callbackExecutor.execute {
            var connection: HttpURLConnection? = null
            var status = 0
            var response: JSONObject? = null
            try {
                connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.connectTimeout = ANSWER_CALLBACK_TIMEOUT_MS
                connection.readTimeout = ANSWER_CALLBACK_TIMEOUT_MS
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
                status = connection.responseCode
                Log.i(TAG, "answer callback for $callId: HTTP $status")
                if (completion != null && status in 200..299) {
                    response = try {
                        JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    } catch (e: Exception) {
                        null
                    }
                }
            } catch (e: Exception) {
                // Exception messages can carry the URL — log the type only.
                Log.w(TAG, "answer callback for $callId failed: ${e.javaClass.simpleName}")
            } finally {
                connection?.disconnect()
            }
            done(status, response)
        }
    }

    // ---------------------------------------------------------------
    // PhoneAccount
    // ---------------------------------------------------------------

    private fun phoneAccountHandle(context: Context): PhoneAccountHandle =
        PhoneAccountHandle(
            ComponentName(context, VoipConnectionService::class.java),
            PHONE_ACCOUNT_ID,
        )

    private fun registerPhoneAccount(
        context: Context,
        telecom: TelecomManager,
        handle: PhoneAccountHandle,
    ) {
        // registerPhoneAccount is idempotent — re-registering the same
        // handle just updates the account. The label is the host app's
        // user-visible name.
        val label = context.applicationInfo.loadLabel(context.packageManager).toString()
        val account = PhoneAccount.builder(handle, label)
            .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
            .build()
        telecom.registerPhoneAccount(account)
    }
}
