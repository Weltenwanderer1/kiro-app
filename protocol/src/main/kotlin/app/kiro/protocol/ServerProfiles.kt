package app.kiro.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One agent of the server: a Hermes profile, as `profiles.list` reports it (0.10). Only what the app shows is kept; paths,
 * models, previews and the rest of the row are ignored on purpose.
 */
data class ServerProfile(
    /** The profile name; the id of everything the app does for this agent (`profile` parameter of the RPCs). */
    val name: String,
    val isDefault: Boolean = false,
    /** The server's display name; empty when none is set. */
    val displayName: String = "",
    /** The server's one-line description of the agent; empty when none is set. */
    val description: String = "",
    val hasAvatar: Boolean = false,
)

/**
 * `profiles.list` (read-only; `include_sessions: false`, so no database is touched for the previews):
 *
 * ```
 * {"profiles": [ {"name": "default", "is_default": true, "display_name": "", "description": "...", "model": "...", "provider": "...",
 *                 "path": "...", "skill_count": 60, "has_avatar": true, "ui_meta": {...}, "ui_meta_revisions": {...}}, ... ],
 *  "bot_mode_protocol": true, "install_id": "..."}
 * ```
 *
 * The parser is tolerant: a row without a usable name is skipped, a wrong type is "not set", and a list without any usable row
 * is an error for the caller to treat as "the server did not tell" (the cached list stays).
 */
object ServerProfiles {
    /** A profile name the app is willing to put into a request: Hermes names are lower-case words with `-`/`_`. */
    private val SAFE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    const val MAX_PROFILES = 64
    private const val MAX_TEXT = 200

    fun parse(result: JsonObject): List<ServerProfile> {
        val rows = result.arr("profiles") ?: return emptyList()
        return parseRows(rows)
    }

    /** Read the listed profile's avatar on the same authenticated gateway, not from an HTTP URL. */
    suspend fun avatar(client: GatewayClient, name: String): ProfileAvatar? {
        if (!SAFE_NAME.matches(name)) return null
        val result = client.call(Rpc.Method.PROFILES_GET_ASSET, Rpc.profileAvatar(name), timeoutMs = 10_000) as? JsonObject ?: return null
        return withContext(Dispatchers.Default) { ProfileAvatar.parse(result) }
    }

    private fun row(o: JsonObject): ServerProfile? {
        val name = (o["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { SAFE_NAME.matches(it) } ?: return null
        return ServerProfile(
            name = name,
            isDefault = o.bool("is_default") == true || name == "default",
            displayName = text(o, "display_name"),
            description = text(o, "description"),
            hasAvatar = o.actualBoolean("has_avatar"),
        )
    }

    private fun text(o: JsonObject, key: String): String = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty().replace(Regex("\\s+"), " ").take(MAX_TEXT)

    /** What the app keeps between starts (offline fallback): roster metadata, never image bytes. */
    fun encode(list: List<ServerProfile>): String = buildJsonArray {
        list.forEach { p ->
            add(buildJsonObject {
                put("name", p.name)
                put("is_default", p.isDefault)
                put("display_name", p.displayName)
                put("description", p.description)
                put("has_avatar", p.hasAvatar)
            })
        }
    }.toString()

    fun decode(text: String?): List<ServerProfile> {
        if (text.isNullOrBlank()) return emptyList()
        val arr = try {
            GatewayJson.parseToJsonElement(text) as? JsonArray
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return parseRows(arr)
    }

    private fun parseRows(rows: JsonArray): List<ServerProfile> = rows.asSequence()
        .mapNotNull { (it as? JsonObject)?.let(::row) }.distinctBy { it.name }.take(MAX_PROFILES).toList()
}
