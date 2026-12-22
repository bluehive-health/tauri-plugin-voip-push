package com.voippush

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

/**
 * The host app's optional native media engine — the code that carries an
 * answered call's audio in this process instead of the webview (see README,
 * "Native call audio"). The app names its implementation class with
 * `<meta-data android:name="com.voippush.MEDIA_ENGINE" android:value="…"/>`
 * in its `<application>`; the class needs a public no-arg constructor. The
 * plugin never links the engine's own SDK.
 *
 * Every method is called on the main thread.
 */
interface NativeCallEngine {
    /** Place this device's leg of [callId] with an access [token] and connect [params]. */
    fun connect(
        context: Context,
        callId: String,
        token: String,
        params: Map<String, String>,
        listener: Listener,
    )

    fun disconnect(callId: String)

    fun setMuted(callId: String, muted: Boolean)

    fun sendDigits(callId: String, digits: String)

    fun interface Listener {
        /**
         * [state] is `connecting` | `ringing` | `connected` | `reconnecting` |
         * `reconnected` | `disconnected` | `failed`. Any thread.
         */
        fun onState(callId: String, state: String, error: String?)
    }
}

/** Engine lookup and the backend's device credential for native media. */
internal object NativeMedia {
    private const val TAG = "voip-push"
    private const val ENGINE_KEY = "com.voippush.MEDIA_ENGINE"
    private const val PREFS_NAME = "voip_push_media"
    private const val CREDENTIAL_KEY = "credential"

    private var loaded = false
    private var engine: NativeCallEngine? = null

    @Synchronized
    fun engine(context: Context): NativeCallEngine? {
        if (!loaded) {
            loaded = true
            engine = load(context.applicationContext)
        }
        return engine
    }

    @Suppress("DEPRECATION")
    private fun load(context: Context): NativeCallEngine? {
        val name = try {
            context.packageManager
                .getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
                .metaData
                ?.getString(ENGINE_KEY)
        } catch (e: Exception) {
            null
        } ?: return null
        return try {
            Class.forName(name).getDeclaredConstructor().newInstance() as NativeCallEngine
        } catch (e: Exception) {
            Log.w(TAG, "media engine $name unavailable", e)
            null
        }
    }

    fun credential(context: Context): String? =
        prefs(context).getString(CREDENTIAL_KEY, null)?.ifEmpty { null }

    /** Store the credential, or remove it when [value] is null or empty. */
    fun setCredential(context: Context, value: String?) {
        val editor = prefs(context).edit()
        if (value.isNullOrEmpty()) editor.remove(CREDENTIAL_KEY) else editor.putString(CREDENTIAL_KEY, value)
        editor.commit()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
