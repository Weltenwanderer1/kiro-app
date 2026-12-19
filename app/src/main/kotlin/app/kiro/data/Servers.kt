package app.kiro.data

import android.content.SharedPreferences
import app.kiro.AgentDirectory
import app.kiro.ChatHubPrefs
import app.kiro.protocol.LiveModel
import app.kiro.protocol.LiveModelChoice
import app.kiro.protocol.ModelOption
import app.kiro.protocol.QuickPickStore
import app.kiro.push.NtfyEndpoint
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 0.11: several Hermes servers. Server ids are short strings ("1", "2", ...). The first server keeps the storage names of 0.10
 * ([ServerIds.name]), so an install from before 0.11 is server "1" without anything being moved; every other server gets its own
 * names with the id appended. Nothing of one server is ever read from the slot of another.
 */
object ServerIds {
    /** The server of an install from before 0.11: the old, un-suffixed storage names. */
    const val FIRST = "1"

    /** At most this many servers can be set up (memory: one live socket, plus the push streams). */
    const val MAX = 5

    /** `base` for the first server, `base-<id>` for the others; [ext] (e.g. ".bin") comes last. */
    fun name(base: String, id: String, ext: String = ""): String = if (id == FIRST) base + ext else "$base-$id$ext"

    /** Preference key of a per-server value: un-suffixed for the first server, `key@<id>` for the others. */
    fun key(base: String, id: String): String = if (id == FIRST) base else "$base@$id"

    /** A small number for ids in request codes and notification ids; 0 for the first server, so its codes are those of 0.10. */
    fun slot(id: String): Int = ((id.toIntOrNull() ?: 1) - 1).coerceIn(0, 99)

    fun valid(id: String?): Boolean = id != null && id.isNotEmpty() && id.length <= 3 && id.all { it.isDigit() } && id != "0"
}

/** One server as the servers screen and the quick switch show it. */
data class ServerInfo(
    val id: String,
    val label: String,
    val url: String,
    val username: String,
    /** "Phone actions allowed": actions that come from this server are executed. */
    val phoneActions: Boolean,
    /** "Updates from this server": its own update source (`:8766/latest.json`) is used. At most one server has it. */
    val updates: Boolean,
    val signedIn: Boolean = true,
)

/**
 * The preferences that belong to one server, as a view on the shared preferences file: [id] picks the keys. The view of the
 * first server reads and writes the keys of 0.10 as they were.
 */
class ServerScope(private val prefs: SharedPreferences, private val idOf: () -> String) : ChatHubPrefs, QuickPickStore {
    val id: String get() = idOf()
    private fun k(base: String) = ServerIds.key(base, id)

    /** The address of the Hermes server; empty until the setup screen stored one. */
    var serverUrl: String
        get() = prefs.getString(k("server_url"), null) ?: ""
        set(v) = prefs.edit().putString(k("server_url"), v).apply()

    var username: String
        get() = prefs.getString(k("username"), "") ?: ""
        set(v) = prefs.edit().putString(k("username"), v).apply()

    /** What the owner calls this server; the host name until it is renamed. */
    var label: String
        get() = prefs.getString(k("server_label"), null)?.takeIf { it.isNotBlank() } ?: hostOf(serverUrl)
        set(v) = prefs.edit().putString(k("server_label"), v.trim().take(MAX_LABEL)).apply()

    /** Phone actions of this server are executed. Off for a new server; written as on for an install from before 0.11. */
    var actionsEnabled: Boolean
        get() = prefs.getBoolean(k("actions_enabled"), false)
        set(v) = prefs.edit().putBoolean(k("actions_enabled"), v).apply()

    var pushEnabled: Boolean
        get() = prefs.getBoolean(k("push_enabled"), false)
        set(v) = prefs.edit().putBoolean(k("push_enabled"), v).apply()

    var pushPort: Int
        get() = prefs.getInt(k("push_port"), NtfyEndpoint.DEFAULT_PORT).takeIf { it in 1..65535 } ?: NtfyEndpoint.DEFAULT_PORT
        set(v) = prefs.edit().putInt(k("push_port"), v).apply()

    var ntfyUrl: String
        get() = prefs.getString(k("ntfy_url"), null) ?: ""
        set(v) = prefs.edit().putString(k("ntfy_url"), v.trim()).apply()

    var pushTopic: String
        get() = prefs.getString(k("push_topic"), null) ?: ""
        set(v) = prefs.edit().putString(k("push_topic"), NtfyEndpoint.cleanTopic(v)).apply()

    var pushActionTopic: String
        get() = prefs.getString(k("push_action_topic"), null) ?: ""
        set(v) = prefs.edit().putString(k("push_action_topic"), NtfyEndpoint.cleanTopic(v)).apply()

    var agentsAll: Boolean
        get() = prefs.getBoolean(k("agents_all"), true)
        set(v) = prefs.edit().putBoolean(k("agents_all"), v).apply()

    var agentsCache: String?
        get() = prefs.getString(k("agents_cache"), null)
        set(v) = prefs.edit().apply { if (v == null) remove(k("agents_cache")) else putString(k("agents_cache"), v) }.apply()

    var selectedContact: String
        get() = prefs.getString(k("selected_contact"), "default") ?: "default"
        set(v) = prefs.edit().putString(k("selected_contact"), v).apply()

    var liveModel: String?
        get() = prefs.getString(k("live_model"), null)?.takeIf { it.contains('|') }
        set(v) = prefs.edit().apply { if (v == null) remove(k("live_model")) else putString(k("live_model"), v) }.apply()

    var liveEffort: String
        get() = LiveModel.effortOrDefault(prefs.getString(k("live_effort"), null))
        set(v) = prefs.edit().putString(k("live_effort"), LiveModel.effortOrDefault(v)).apply()

    override fun liveChoice(): LiveModelChoice {
        val parts = liveModel?.split('|', limit = 2)
        return LiveModelChoice(provider = parts?.getOrNull(0), model = parts?.getOrNull(1), effort = liveEffort)
    }

    fun setLiveModel(option: ModelOption) { liveModel = "${option.provider}|${option.id}" }

    override fun lastSession(profile: String): String? = prefs.getString(k("last_session_$profile"), null)

    override fun setLastSession(profile: String, sessionId: String?) {
        prefs.edit().apply { if (sessionId == null) remove(k("last_session_$profile")) else putString(k("last_session_$profile"), sessionId) }.apply()
    }

    /**
     * 0.13: the quick picker's recent models, recommendation cache and "New" badge, and "Offer in chat" ([app.kiro.protocol.QuickPicker]).
     * 0.13.1: also the last Hermes update check ([app.kiro.protocol.HermesUpdateHint]).
     */
    override fun read(name: String): String? = prefs.getString(k(name), null)

    override fun write(name: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(k(name)) else putString(k(name), value) }.apply()
    }

    /** Forgets everything stored for this server (removal). */
    fun wipe() {
        val suffix = if (id == ServerIds.FIRST) null else "@$id"
        val e = prefs.edit()
        for (key in prefs.all.keys) {
            val mine = if (suffix == null) key in LEGACY_KEYS || ('@' !in key && FIRST_SERVER_PREFIXES.any { key.startsWith(it) }) else key.endsWith(suffix)
            if (mine) e.remove(key)
        }
        e.commit()
    }

    companion object {
        const val MAX_LABEL = 40

        /** The keys of the first server (the names of 0.10); the other servers' keys carry `@<id>`. */
        val LEGACY_KEYS = setOf(
            "server_url", "username", "server_label", "actions_enabled", "push_enabled", "push_port", "ntfy_url", "push_topic", "push_action_topic",
            "agents_all", "agents_cache", "selected_contact", "live_model", "live_effort",
        )

        /** Per-agent (and 0.13, 0.13.1) keys of the first server: the name starts with one of these and has no `@<id>`. */
        val FIRST_SERVER_PREFIXES = listOf("last_session_", "quick_", "chat_offer", "hermes_update_")

        fun hostOf(url: String): String = url.toHttpUrlOrNull()?.host ?: url
    }
}
