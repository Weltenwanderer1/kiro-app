package app.kiro.data

import android.content.Context
import android.content.SharedPreferences
import app.kiro.AgentDirectory
import app.kiro.ChatHubPrefs
import app.kiro.BuildConfig
import app.kiro.protocol.LiveModel
import app.kiro.protocol.LiveModelChoice
import app.kiro.protocol.ModelOption
import app.kiro.protocol.HostAddress
import app.kiro.push.NtfyEndpoint
import app.kiro.update.QuietAttempt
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
 * 0.10: nothing about a particular server is built in any more; the address comes from the setup screen (or, for an install
 * from before 0.10, from what its sign-in stored).
 */
class Settings(
    val prefs: SharedPreferences,
    /** The sign-in session of an earlier version is there (its cookie file is not empty): an install that existed before 0.10. */
    hadSession: Boolean = false,
) : WakeConfig, UpdatePrefs, ChatHubPrefs {
    constructor(context: Context) : this(
        devicePrefs(context),
        hadSession = context.getSharedPreferences("kiro_session", Context.MODE_PRIVATE).all.isNotEmpty(),
    )

    init {
        SettingsMigration.run(prefs, hadSession)
    }

    // ---- 0.11: several servers. Everything that belongs to one server is read from the active one (see ServerScope). ----

    /** The server ids in the order the owner sees them. A pre-0.11 server that no list names yet (its address is stored) is server 1. */
    @Synchronized
    fun serverIds(): List<String> {
        val stored = prefs.getString(KEY_SERVER_IDS, null)?.split(',')?.filter { ServerIds.valid(it) }.orEmpty()
        if (stored.isNotEmpty()) return stored.distinct()
        if (prefs.getString("server_url", null).isNullOrBlank()) return emptyList()
        // The migrated 0.10 setup is server 1; from here on no id up to 1 is ever handed out again.
        prefs.edit().putString(KEY_SERVER_IDS, ServerIds.FIRST).putInt(KEY_SEQ, maxOf(prefs.getInt(KEY_SEQ, 0), 1)).apply()
        return listOf(ServerIds.FIRST)
    }

    /** The id of the active server; with none set up, the slot a first server would take. */
    val activeId: String
        get() {
            val ids = serverIds()
            val wanted = prefs.getString(KEY_ACTIVE, null)
            return when {
                wanted != null && wanted in ids -> wanted
                ids.isNotEmpty() -> ids.first()
                else -> ServerIds.FIRST
            }
        }

    /** The preferences of one server (any id, set up or not). */
    fun server(id: String): ServerScope = ServerScope(prefs) { id }

    /** The preferences of the active server; follows a switch. */
    val active: ServerScope = ServerScope(prefs) { activeId }

    fun serverInfo(id: String, signedIn: Boolean = true): ServerInfo {
        val s = server(id)
        return ServerInfo(id, s.label, s.serverUrl, s.username, s.actionsEnabled, updatesServerId == id, signedIn)
    }

    /**
     * The id a server added now would get: the next number never used before. An id is never handed out twice (not after a removal, not
     * after the last server was removed), so a late notification or intent that still names a removed server cannot reach a new one.
     * "1" is only ever the server of a fresh install's first setup or of the migrated 0.10 setup.
     */
    @Synchronized
    fun nextServerId(): String {
        val ids = serverIds()
        val top = maxOf(prefs.getInt(KEY_SEQ, 0), ids.maxOfOrNull { it.toInt() } ?: 0)
        return (top + 1).toString()
    }

    /** Adds [id] to the list (at the end) with its address and user; false when the list is full or [id] is there. */
    @Synchronized
    fun addServer(id: String, url: String, user: String): Boolean {
        val ids = serverIds()
        if (id in ids || ids.size >= ServerIds.MAX || !ServerIds.valid(id)) return false
        val s = server(id)
        s.serverUrl = url
        s.username = user
        val e = prefs.edit().putString(KEY_SERVER_IDS, (ids + id).joinToString(",")).putInt(KEY_SEQ, maxOf(prefs.getInt(KEY_SEQ, 0), id.toInt()))
        if (ids.isEmpty()) e.putString(KEY_ACTIVE, id)
        e.commit()
        return true
    }

    fun setActive(id: String) {
        if (id in serverIds()) prefs.edit().putString(KEY_ACTIVE, id).commit()
    }

    /** Takes [id] off the list and forgets its preferences; the update source moves on when it was this server's. */
    @Synchronized
    fun removeServer(id: String) {
        val ids = serverIds()
        if (id !in ids) return
        val rest = ids - id
        // The counter keeps the removed id: it is never given to another server.
        val e = prefs.edit().putString(KEY_SERVER_IDS, rest.joinToString(",")).putInt(KEY_SEQ, maxOf(prefs.getInt(KEY_SEQ, 0), ids.maxOf { it.toInt() }))
        if (prefs.getString(KEY_ACTIVE, null) == id) { if (rest.isEmpty()) e.remove(KEY_ACTIVE) else e.putString(KEY_ACTIVE, rest.first()) }
        if (prefs.getString(KEY_UPDATES, null) == id) e.remove(KEY_UPDATES).advanceUpdateSource()
        e.commit()
        server(id).wipe()
    }

    /** The one server whose own update source is used (`:8766/latest.json`); none = GitHub only. */
    var updatesServerId: String?
        get() = prefs.getString(KEY_UPDATES, null)?.takeIf { it in serverIds() }
        set(v) {
            if (v == prefs.getString(KEY_UPDATES, null)) return
            prefs.edit().apply { if (v == null) remove(KEY_UPDATES) else putString(KEY_UPDATES, v) }
                .advanceUpdateSource().commit()
        }

    val updatesSourceRevision: Long get() = prefs.getLong("update_source_revision", 0L)

    private fun SharedPreferences.Editor.advanceUpdateSource() = putLong("update_source_revision", updatesSourceRevision + 1)

    /** Turns the update source of [id] on (every other server's goes off) or off. */
    fun setUpdatesFrom(id: String, on: Boolean) {
        if (on) updatesServerId = id else if (updatesServerId == id) updatesServerId = null
    }

    /** The address of the server whose update source is used, or "" when there is none. */
    val updatesServerUrl: String get() = updatesServerId?.let { server(it).serverUrl }.orEmpty()

    /** The address of the Hermes server; empty until the setup screen stored one (a fresh install has none). */
    var serverUrl: String
        get() = active.serverUrl
        set(v) { active.serverUrl = v }

    var username: String
        get() = active.username
        set(v) { active.username = v }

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
        get() = active.liveModel
        set(v) { active.liveModel = v }

    /** The thinking depth of a new live conversation: low (default), none = thinking off, medium or high. Per server (0.11). */
    var liveEffort: String
        get() = active.liveEffort
        set(v) { active.liveEffort = v }

    /** [liveModel] and [liveEffort] as one value for [LiveModel.resolve]. */
    override fun liveChoice(): LiveModelChoice = active.liveChoice()

    fun setLiveModel(option: ModelOption) = active.setLiveModel(option)

    /**
     * Chat: show the server's own notices in the conversation, e.g. "[IMPORTANT: Background process … finished]" or a finished
     * Kanban task (rows the server marks as a notice, see [app.kiro.protocol.ChatItem.Notice]). Default OFF.
     */
    var showServerNotices: Boolean
        get() = prefs.getBoolean("show_server_notices", false)
        set(v) = prefs.edit().putBoolean("show_server_notices", v).apply()

    /** Chat: show the tool chips ("web_search · …") between the messages. Default OFF; hiding changes only what is drawn. */
    var showToolCalls: Boolean
        get() = prefs.getBoolean("show_tool_calls", false)
        set(v) = prefs.edit().putBoolean("show_tool_calls", v).apply()

    /** Device-wide explicit opt-in; absent on both a fresh install and an upgrade. */
    val lockScreenMessagePreviews: Boolean
        get() = prefs.getBoolean(KEY_LOCK_SCREEN_MESSAGE_PREVIEWS, false)

    /**
     * Push messages (ntfy stream in a foreground service) and the "Kiro ist fertig" notices that ride on it. On for an install
     * that existed before 0.10 (the migration writes it down), off for a fresh one: no service and no permanent notification
     * until the owner has a ntfy server and switches it on.
     */
    var pushEnabled: Boolean
        get() = active.pushEnabled
        set(v) { active.pushEnabled = v }

    /** Port of the ntfy server on the gateway's host; used only while no [ntfyUrl] is set (the setting every install before 0.10 had). */
    var pushPort: Int
        get() = active.pushPort
        set(v) { active.pushPort = v }

    /**
     * "ntfy server URL" (0.10). Empty = the legacy form: the gateway's host with [pushPort], in the scheme of the gateway. A
     * stored URL is used as it is (https:// or a private http:// address; its path and port count).
     */
    var ntfyUrl: String
        get() = active.ntfyUrl
        set(v) { active.ntfyUrl = v }

    /** The ntfy topic of reports and "Kiro ist fertig" (the inbox). Empty = nothing to listen to. */
    var pushTopic: String
        get() = active.pushTopic
        set(v) { active.pushTopic = v }

    /** The ntfy topic of the phone actions. Empty = none (then no action can arrive). */
    var pushActionTopic: String
        get() = active.pushActionTopic
        set(v) { active.pushActionTopic = v }

    /** What the assistant is called in the app (the default agent's name). "Hey Kiro" stays the wake phrase. */
    var assistantName: String
        get() = AgentDirectory.cleanAssistantName(prefs.getString("assistant_name", null))
        set(v) = prefs.edit().putString("assistant_name", AgentDirectory.cleanAssistantName(v)).apply()

    /**
     * Show every agent (Hermes profile) of the server. Off only for an install that existed before 0.10: it keeps its three
     * agents until the owner switches this on. A fresh install shows what the server lists.
     */
    var agentsAll: Boolean
        get() = active.agentsAll
        set(v) { active.agentsAll = v }

    /** The last agent list the server gave (JSON, see [ServerProfiles]): the offline fallback. */
    var agentsCache: String?
        get() = active.agentsCache
        set(v) { active.agentsCache = v }

    /**
     * Phone actions (0.4): Kiro may set timers, start navigation, ... Per server since 0.11 and off for a server that was just added;
     * an install from before 0.11 keeps what it had (written down by [SettingsMigration]). Off: actions from that server are dropped.
     */
    var actionsEnabled: Boolean
        get() = active.actionsEnabled
        set(v) { active.actionsEnabled = v }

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

    override var lastSource: String?
        get() = prefs.getString("update_last_source", null)
        set(v) = prefs.edit().putString("update_last_source", v).apply()

    override fun saveAnnouncement(source: String?, json: String?, apkUrl: String?, checkedAt: Long, readyCode: Long) {
        prefs.edit().putString("update_last_source", source).putString("update_last_json", json)
            .putString("update_last_apk_url", apkUrl).putLong("update_last_check", checkedAt)
            .putLong("update_pending_code", readyCode).commit()
    }

    /** 0.16, of the phone like the other update values. On by default. */
    override var autoInstall: Boolean
        get() = prefs.getBoolean("update_auto_install", true)
        set(v) { prefs.edit().putBoolean("update_auto_install", v).commit() }

    override var autoRefusedCode: Long
        get() = prefs.getLong("update_auto_refused", 0L).coerceAtLeast(0L)
        set(v) { prefs.edit().putLong("update_auto_refused", v).commit() }

    override val legacyQuietCode: Long
        get() = prefs.getLong("update_quiet_code", 0L).coerceAtLeast(0L)

    override val quietAttempt: QuietAttempt?
        get() = prefs.getString("update_quiet_attempt", null)?.split('|', limit = 4)?.takeIf { it.size == 4 }?.let {
            val version = it[0].toLongOrNull()?.takeIf { n -> n > 0 } ?: return@let null
            val session = it[1].toIntOrNull()?.takeIf { n -> n >= 0 } ?: return@let null
            val started = it[2].toLongOrNull() ?: return@let null
            QuietAttempt(version, session, started, it[3])
        }

    override fun recordQuietAttempt(attempt: QuietAttempt): Boolean = prefs.edit().putString(
        "update_quiet_attempt", "${attempt.versionCode}|${attempt.sessionId}|${attempt.startedAtMs}|${attempt.source}",
    ).commit()

    override fun finishQuietAttempt(refused: Long?, updated: Long?) {
        prefs.edit().remove("update_quiet_attempt").remove("update_quiet_code").apply {
            if (refused != null) putLong("update_auto_refused", refused)
            if (updated != null) putLong("update_quiet_updated", updated)
        }.commit()
    }

    override var quietUpdatedCode: Long
        get() = prefs.getLong("update_quiet_updated", 0L)
        set(v) { prefs.edit().putLong("update_quiet_updated", v).commit() }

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
        get() = active.selectedContact
        set(v) { active.selectedContact = v }

    override fun lastSession(profile: String): String? = active.lastSession(profile)

    override fun setLastSession(profile: String, sessionId: String?) = active.setLastSession(profile, sessionId)

    companion object {
        internal const val KEY_LOCK_SCREEN_MESSAGE_PREVIEWS = "lock_screen_message_previews"
        internal fun devicePrefs(context: Context) = context.getSharedPreferences("kiro_settings", Context.MODE_PRIVATE)

        const val KEY_SERVER_IDS = "server_ids"
        const val KEY_ACTIVE = "active_server"
        const val KEY_UPDATES = "updates_server"
        const val KEY_SEQ = "server_seq"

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
