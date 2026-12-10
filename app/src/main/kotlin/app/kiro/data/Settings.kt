package app.kiro.data

import android.content.Context
import android.content.SharedPreferences
import app.kiro.AgentDirectory
import app.kiro.BuildConfig
import app.kiro.protocol.LiveModel
import app.kiro.protocol.LiveModelChoice
import app.kiro.protocol.ModelOption
import app.kiro.protocol.HostAddress
import app.kiro.push.NtfyEndpoint
import app.kiro.update.UpdatePrefs
import app.kiro.voice.local.SpeechMode
import app.kiro.voice.local.SpeechModels
import app.kiro.voice.local.UtteranceEndpointer
import app.kiro.wake.WakeConfig
import app.kiro.wake.WakeMode
import app.kiro.wake.WakeThreshold
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Non-secret preferences. The password is never stored; the session cookies live in [PersistentCookieJar].
 *
 * 0.10: nothing about a particular server is built in any more. [legacyServer] is the address that installs from before 0.10
 * relied on without ever storing it; it comes from the build environment (see `app/build.gradle.kts`), is blank in a build
 * without it, and is only ever used by [SettingsMigration] for an install that already existed.
 */
class Settings(
    val prefs: SharedPreferences,
    legacyServer: String = BuildConfig.LEGACY_SERVER,
    /** The sign-in session of an earlier version is there (its cookie file is not empty): an install that existed before 0.10. */
    hadSession: Boolean = false,
) : WakeConfig, UpdatePrefs {
    constructor(context: Context) : this(
        context.getSharedPreferences("kiro_settings", Context.MODE_PRIVATE),
        BuildConfig.LEGACY_SERVER,
        hadSession = context.getSharedPreferences("kiro_session", Context.MODE_PRIVATE).all.isNotEmpty(),
    )

    init {
        SettingsMigration.run(prefs, legacyServer, hadSession)
    }

    /** The address of the Hermes server; empty until the setup screen stored one (a fresh install has none). */
    var serverUrl: String
        get() = prefs.getString("server_url", null) ?: ""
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

    /**
     * Push messages (ntfy stream in a foreground service) and the "Kiro ist fertig" notices that ride on it. On for an install
     * that existed before 0.10 (the migration writes it down), off for a fresh one: no service and no permanent notification
     * until the owner has a ntfy server and switches it on.
     */
    var pushEnabled: Boolean
        get() = prefs.getBoolean("push_enabled", false)
        set(v) = prefs.edit().putBoolean("push_enabled", v).apply()

    /** Port of the ntfy server on the gateway's host; used only while no [ntfyUrl] is set (the setting every install before 0.10 had). */
    var pushPort: Int
        get() = prefs.getInt("push_port", NtfyEndpoint.DEFAULT_PORT).takeIf { it in 1..65535 } ?: NtfyEndpoint.DEFAULT_PORT
        set(v) = prefs.edit().putInt("push_port", v).apply()

    /**
     * "ntfy server URL" (0.10). Empty = the legacy form: the gateway's host with [pushPort], in the scheme of the gateway. A
     * stored URL is used as it is (https:// or a private http:// address; its path and port count).
     */
    var ntfyUrl: String
        get() = prefs.getString("ntfy_url", null) ?: ""
        set(v) = prefs.edit().putString("ntfy_url", v.trim()).apply()

    /** The ntfy topic of reports and "Kiro ist fertig" (the inbox). Empty = nothing to listen to. */
    var pushTopic: String
        get() = prefs.getString("push_topic", null) ?: ""
        set(v) = prefs.edit().putString("push_topic", NtfyEndpoint.cleanTopic(v)).apply()

    /** The ntfy topic of the phone actions. Empty = none (then no action can arrive). */
    var pushActionTopic: String
        get() = prefs.getString("push_action_topic", null) ?: ""
        set(v) = prefs.edit().putString("push_action_topic", NtfyEndpoint.cleanTopic(v)).apply()

    /** What the assistant is called in the app (the default agent's name). "Hey Kiro" stays the wake phrase. */
    var assistantName: String
        get() = AgentDirectory.cleanAssistantName(prefs.getString("assistant_name", null))
        set(v) = prefs.edit().putString("assistant_name", AgentDirectory.cleanAssistantName(v)).apply()

    /**
     * Show every agent (Hermes profile) of the server. Off only for an install that existed before 0.10: it keeps its three
     * agents until the owner switches this on. A fresh install shows what the server lists.
     */
    var agentsAll: Boolean
        get() = prefs.getBoolean("agents_all", true)
        set(v) = prefs.edit().putBoolean("agents_all", v).apply()

    /** The last agent list the server gave (JSON, see [ServerProfiles]): the offline fallback. */
    var agentsCache: String?
        get() = prefs.getString("agents_cache", null)
        set(v) = prefs.edit().apply { if (v == null) remove("agents_cache") else putString("agents_cache", v) }.apply()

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

    override var lastApkUrl: String?
        get() = prefs.getString("update_last_apk_url", null)
        set(v) = prefs.edit().apply { if (v == null) remove("update_last_apk_url") else putString("update_last_apk_url", v) }.apply()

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
        /**
         * Normalises what the user typed; null if it is not a usable http(s) URL. Without a scheme the address is `http://` when it
         * is a private IP address (Tailscale, home network: the only places clear text is allowed to go) and `https://` for
         * anything else, a host name included.
         */
        fun normalizeServerUrl(input: String): String? {
            var s = input.trim()
            if (s.isEmpty() || s.endsWith("://")) return null
            s = s.trimEnd('/')
            if (!s.contains("://")) {
                val host = "http://$s".toHttpUrlOrNull()?.host ?: return null
                s = (if (HostAddress.clearTextAllowed(host)) "http://" else "https://") + s
            }
            val u = s.toHttpUrlOrNull() ?: return null
            if (u.scheme != "http" && u.scheme != "https") return null
            if (u.host.isBlank()) return null
            return u.toString().trimEnd('/')
        }
    }
}
