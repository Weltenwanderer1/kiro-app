package app.kiro.protocol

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
    private const val MAX_PROFILES = 64
    private const val MAX_TEXT = 200

    fun parse(result: JsonObject): List<ServerProfile> {
        val rows = result.arr("profiles") ?: return emptyList()
        return rows.mapNotNull { (it as? JsonObject)?.let(::row) }.distinctBy { it.name }.take(MAX_PROFILES)
    }

    private fun row(o: JsonObject): ServerProfile? {
        val name = (o["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { SAFE_NAME.matches(it) } ?: return null
        return ServerProfile(
            name = name,
            isDefault = o.bool("is_default") == true || name == "default",
            displayName = text(o, "display_name"),
            description = text(o, "description"),
        )
    }

    private fun text(o: JsonObject, key: String): String = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty().replace(Regex("\\s+"), " ").take(MAX_TEXT)

    /** What the app keeps between starts (offline fallback): the same four fields as JSON. Never throws on read; garbage is an empty list. */
    fun encode(list: List<ServerProfile>): String = buildJsonArray {
        list.forEach { p ->
            add(buildJsonObject {
                put("name", p.name)
                put("is_default", p.isDefault)
                put("display_name", p.displayName)
                put("description", p.description)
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
        return arr.mapNotNull { (it as? JsonObject)?.let(::row) }.distinctBy { it.name }.take(MAX_PROFILES)
    }
}
