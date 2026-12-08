package app.kiro.data

import android.content.Context
import android.content.SharedPreferences
import app.kiro.protocol.LiveModel
import app.kiro.protocol.LiveModelChoice
import app.kiro.protocol.ModelOption
import app.kiro.update.UpdatePrefs
import app.kiro.voice.local.SpeechMode
import app.kiro.voice.local.SpeechModels
import app.kiro.voice.local.UtteranceEndpointer
import app.kiro.wake.WakeConfig
import app.kiro.wake.WakeMode
import app.kiro.wake.WakeThreshold
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Non-secret preferences. The password is never stored; the session cookies live in [PersistentCookieJar]. */
class Settings(val prefs: SharedPreferences) : WakeConfig, UpdatePrefs {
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

    /**
     * Talk mode: talking over Kiro's reading interrupts it. Off by default since 0.9.1: without headphones the microphone hears
     * Kiro's own voice and the reading interrupts itself. The key is only ever written by the switch in the live overlay, so a
     * stored value is a deliberate choice and stays; with no key the default applies (no migration needed).
     */
    var talkBargeIn: Boolean
        get() = prefs.getBoolean("talk_barge_in", false)
        set(v) = prefs.edit().putBoolean("talk_barge_in", v).apply()

    // ---- Spracherkennung (0.9) ----

    /** "Lokal" (default: the model on the phone as soon as it is downloaded, else Android), "Android", or "Server". */
    var speechMode: SpeechMode
        get() = SpeechMode.of(prefs.getString("speech_mode", null))
        set(v) = prefs.edit().putString("speech_mode", v.code).apply()

    /** Which downloaded model the local recognizer uses (an id of [SpeechModels]). */
    var speechModelId: String
        get() = SpeechModels.byId(prefs.getString("speech_model", null))?.id ?: SpeechModels.default.id
        set(v) = prefs.edit().putString("speech_model", v).apply()

    /**
     * The model may come down on its own (when local recognition is chosen or default and it is missing, and at the first talk).
     * Off after the user cancelled a download or deleted the model; on again with "Laden" or by picking "Lokal".
     */
    var speechAutoDownload: Boolean
        get() = prefs.getBoolean("speech_auto_download", true)
        set(v) = prefs.edit().putBoolean("speech_auto_download", v).apply()

    /** The pause (ms) after which the local recognizer treats an utterance as finished. */
    var speechSilenceMs: Int
        get() = UtteranceEndpointer.clampSilence(prefs.getInt("speech_silence_ms", UtteranceEndpointer.DEFAULT_SILENCE_MS))
        set(v) = prefs.edit().putInt("speech_silence_ms", UtteranceEndpointer.clampSilence(v)).apply()

    // ---- Modell für Live-Gespräche (0.9) ----

    /** The model a new live conversation starts with, as "provider|id"; null = never chosen (then Haiku, see [LiveModel]). */
    var liveModel: String?
        get() = prefs.getString("live_model", null)?.takeIf { it.contains('|') }
        set(v) = prefs.edit().apply { if (v == null) remove("live_model") else putString("live_model", v) }.apply()

    /** The thinking depth of a new live conversation: low (default), none = thinking off, medium or high. */
    var liveEffort: String
        get() = LiveModel.effortOrDefault(prefs.getString("live_effort", null))
        set(v) = prefs.edit().putString("live_effort", LiveModel.effortOrDefault(v)).apply()

    /** [liveModel] and [liveEffort] as one value for [LiveModel.resolve]. */
    fun liveChoice(): LiveModelChoice {
        val parts = liveModel?.split('|', limit = 2)
        return LiveModelChoice(provider = parts?.getOrNull(0), model = parts?.getOrNull(1), effort = liveEffort)
    }

    fun setLiveModel(option: ModelOption) { liveModel = "${option.provider}|${option.id}" }

    /** Chat: show the tool chips ("web_search · …") between the messages. Default OFF; hiding changes only what is drawn. */
    var showToolCalls: Boolean
        get() = prefs.getBoolean("show_tool_calls", false)
        set(v) = prefs.edit().putBoolean("show_tool_calls", v).apply()

    /** Push messages (ntfy stream in a foreground service) and the "Kiro ist fertig" notices that ride on it. */
    var pushEnabled: Boolean
        get() = prefs.getBoolean("push_enabled", true)
        set(v) = prefs.edit().putBoolean("push_enabled", v).apply()

    /** Port of the ntfy server on the gateway's host. */
    var pushPort: Int
        get() = prefs.getInt("push_port", 2586).takeIf { it in 1..65535 } ?: 2586
        set(v) = prefs.edit().putInt("push_port", v).apply()

    /** Phone actions (0.4): Kiro may set timers, start navigation, ... Off: actions only appear in the inbox as "ignoriert". */
    var actionsEnabled: Boolean
        get() = prefs.getBoolean("actions_enabled", true)
        set(v) = prefs.edit().putBoolean("actions_enabled", v).apply()

    /** Phone actions: harmless ones run at once. Off: every action asks first. */
    var actionsDirect: Boolean
        get() = prefs.getBoolean("actions_direct", true)
        set(v) = prefs.edit().putBoolean("actions_direct", v).apply()

    // ---- "Hey Kiro" (0.6) ----

    /** The activation word. Default OFF: nothing listens until the user switches it on. */
    override var wakeEnabled: Boolean
        get() = prefs.getBoolean("wake_enabled", false)
        set(v) = prefs.edit().putBoolean("wake_enabled", v).apply()

    /** Only while charging (default) or always. */
    override var wakeMode: WakeMode
        get() = WakeMode.of(prefs.getString("wake_mode", null))
        set(v) = prefs.edit().putString("wake_mode", v.code).apply()

    /** "Auch bei gesperrtem Handy": default OFF. Off: a locked phone only gets a hint to unlock. */
    override var wakeWhenLocked: Boolean
        get() = prefs.getBoolean("wake_when_locked", false)
        set(v) = prefs.edit().putBoolean("wake_when_locked", v).apply()

    override var wakeThreshold: WakeThreshold
        get() = WakeThreshold.of(prefs.getString("wake_threshold", null))
        set(v) = prefs.edit().putString("wake_threshold", v.code).apply()

    /** Conversations the activation word started that nobody used. Stays on the phone. */
    override var wakeFalseStarts: Int
        get() = prefs.getInt("wake_false_starts", 0).coerceAtLeast(0)
        set(v) = prefs.edit().putInt("wake_false_starts", v.coerceAtLeast(0)).apply()

    /** The "Heute" card is folded (0.7). */
    var heuteCollapsed: Boolean
        get() = prefs.getBoolean("heute_collapsed", false)
        set(v) = prefs.edit().putBoolean("heute_collapsed", v).apply()

    // ---- updates inside the app (0.7) ----

    override var lastCheckAtMs: Long
        get() = prefs.getLong("update_last_check", 0L).coerceAtLeast(0L)
        set(v) = prefs.edit().putLong("update_last_check", v).apply()

    override var lastJson: String?
        get() = prefs.getString("update_last_json", null)
        set(v) = prefs.edit().apply { if (v == null) remove("update_last_json") else putString("update_last_json", v) }.apply()

    override var pendingCode: Long
        get() = prefs.getLong("update_pending_code", 0L).coerceAtLeast(0L)
        set(v) = prefs.edit().putLong("update_pending_code", v).apply()

    /** The notification permission was asked once; after a refusal the settings explain instead of asking again. */
    var notificationPermissionAsked: Boolean
        get() = prefs.getBoolean("notification_permission_asked", false)
        set(v) = prefs.edit().putBoolean("notification_permission_asked", v).apply()

    /**
     * 0.9.4 "Senden planen": the question about exact alarms ("Wecker & Erinnerungen") was shown once. It is never shown again, whatever
     * the answer was; the overview of the scheduled messages keeps the way to the system setting.
     */
    var exactAlarmAsked: Boolean
        get() = prefs.getBoolean("exact_alarm_asked", false)
        set(v) = prefs.edit().putBoolean("exact_alarm_asked", v).apply()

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
