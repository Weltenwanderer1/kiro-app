package app.kiro.data

import app.kiro.protocol.GatewayJson
import app.kiro.protocol.SeenSession
import app.kiro.protocol.SeenSessionStorage
import app.kiro.protocol.arr
import app.kiro.protocol.bool
import app.kiro.protocol.double
import app.kiro.protocol.long
import app.kiro.protocol.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * The rows the "Gespräche" list has seen (0.9.5), one file per profile in the app's private files folder, sealed with the Keystore key
 * of the [SecureBox] like the offline queue and replaced atomically. Only list metadata (id, title, source, last activity, pinned,
 * when seen, 0.9.6: when the user last looked at it): no messages, no previews. Never throws; a file that cannot be read loads as empty (the list refills it).
 */
class EncryptedSeenSessionStorage(private val dir: File, private val box: SecureBox) : SeenSessionStorage {
    private fun fileOf(profile: String) = File(dir, "seen-" + profile.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "x" } + ".bin")

    @Synchronized
    override fun save(profile: String, rows: List<SeenSession>) {
        try {
            val file = fileOf(profile)
            if (rows.isEmpty()) {
                file.delete()
                return
            }
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText(box.seal(encode(rows)))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: Exception) {
            // Out of space or a Keystore hiccup: the remembered rows in memory stay right, the next change tries again.
        }
    }

    @Synchronized
    override fun load(profile: String): List<SeenSession> = try {
        val file = fileOf(profile)
        if (file.exists()) box.open(file.readText())?.let(::decode).orEmpty() else emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    /** Sign-out or another account: nothing of the old account's list stays behind. */
    @Synchronized
    fun clearAll() {
        runCatching { dir.deleteRecursively() }
    }

    companion object {
        fun encode(rows: List<SeenSession>): String = buildJsonObject {
            put("v", 1)
            put(
                "rows",
                JsonArray(
                    rows.map { r ->
                        buildJsonObject {
                            put("id", r.id)
                            put("title", r.title)
                            r.source?.let { put("source", it) }
                            r.activeAt?.let { put("active", it) }
                            put("pinned", r.pinned)
                            put("seen", r.seenAtMs)
                            r.viewedAtMs?.let { put("viewed", it) }
                            if (r.viewOnly) put("viewOnly", true)
                        }
                    },
                ),
            )
        }.toString()

        fun decode(text: String): List<SeenSession> {
            val root = GatewayJson.parseToJsonElement(text) as? JsonObject ?: return emptyList()
            return root.arr("rows").orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                SeenSession(
                    id = o.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null,
                    title = o.str("title").orEmpty(),
                    source = o.str("source")?.takeIf { it.isNotBlank() },
                    activeAt = o.double("active"),
                    pinned = o.bool("pinned") ?: false,
                    seenAtMs = o.long("seen") ?: return@mapNotNull null,
                    viewedAtMs = o.long("viewed"),
                    viewOnly = o.bool("viewOnly") ?: false,
                )
            }
        }
    }
}
