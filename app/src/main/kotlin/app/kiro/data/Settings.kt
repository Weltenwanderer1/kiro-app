package app.kiro.data

import android.content.Context
import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Non-secret preferences. The password is never stored; the session cookies live in [PersistentCookieJar]. */
class Settings(val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("kiro_settings", Context.MODE_PRIVATE))

    var serverUrl: String
        get() = prefs.getString("server_url", DEFAULT_SERVER) ?: DEFAULT_SERVER
        set(v) = prefs.edit().putString("server_url", v).apply()

    var username: String
        get() = prefs.getString("username", "") ?: ""
        set(v) = prefs.edit().putString("username", v).apply()

    var lockEnabled: Boolean
        get() = prefs.getBoolean("lock_enabled", true)
        set(v) = prefs.edit().putBoolean("lock_enabled", v).apply()

    /** Talk mode: listen again by itself after Kiro has spoken. */
    var talkHandsFree: Boolean
        get() = prefs.getBoolean("talk_hands_free", true)
        set(v) = prefs.edit().putBoolean("talk_hands_free", v).apply()

    /** Talk mode: talking over Kiro's reading interrupts it. */
    var talkBargeIn: Boolean
        get() = prefs.getBoolean("talk_barge_in", true)
        set(v) = prefs.edit().putBoolean("talk_barge_in", v).apply()

    var selectedContact: String
        get() = prefs.getString("selected_contact", "default") ?: "default"
        set(v) = prefs.edit().putString("selected_contact", v).apply()

    fun lastSession(profile: String): String? = prefs.getString("last_session_$profile", null)

    fun setLastSession(profile: String, sessionId: String?) =
        prefs.edit().apply { if (sessionId == null) remove("last_session_$profile") else putString("last_session_$profile", sessionId) }.apply()

    companion object {
        const val DEFAULT_SERVER = "http://100.89.227.22:9120"

        /** Normalises what the user typed; null if it is not a usable http(s) URL. */
        fun normalizeServerUrl(input: String): String? {
            var s = input.trim()
            if (s.isEmpty() || s.endsWith("://")) return null
            s = s.trimEnd('/')
            if (!s.contains("://")) s = "http://$s"
            val u = s.toHttpUrlOrNull() ?: return null
            if (u.scheme != "http" && u.scheme != "https") return null
            if (u.host.isBlank()) return null
            return u.toString().trimEnd('/')
        }
    }
}
