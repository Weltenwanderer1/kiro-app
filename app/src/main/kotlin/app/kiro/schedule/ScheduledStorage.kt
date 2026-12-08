package app.kiro.schedule

import app.kiro.data.SecureBox
import app.kiro.protocol.GatewayJson
import app.kiro.protocol.QueuedAttachment
import app.kiro.protocol.ScheduledMessage
import app.kiro.protocol.ScheduledOutcome
import app.kiro.protocol.ScheduledState
import app.kiro.protocol.ScheduledStorage
import app.kiro.protocol.arr
import app.kiro.protocol.bool
import app.kiro.protocol.long
import app.kiro.protocol.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * The scheduled messages on disk (0.9.4): one blob sealed with the Keystore key of the [SecureBox], like the offline queue, replaced
 * atomically. The file is in the app's private files folder, so an app update keeps it; the key is the same one the queue uses.
 * Never throws. Nothing planned and nothing sent = no file.
 *
 * A file that cannot be read (key gone after a restore, damaged) is not silently overwritten by the next save: it is kept as
 * `<name>.unreadable` first, so a later fix or the user can still get at it.
 */
class EncryptedScheduledStorage(private val file: File, private val box: SecureBox) : ScheduledStorage {
    @Synchronized
    override fun save(state: ScheduledState) {
        try {
            if (state.items.isEmpty() && state.sent.isEmpty()) {
                file.delete()
                return
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(box.seal(encode(state)))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: Exception) {
            // Out of space or a Keystore hiccup: the list in memory stays right, the next change tries again.
        }
    }

    /** What the file holds; empty when there is none, or when it cannot be read (then it is set aside, see above). */
    @Synchronized
    fun load(): ScheduledState {
        if (!file.exists()) return ScheduledState()
        return try {
            val opened = box.open(file.readText())
            if (opened == null) { keepUnreadable(); ScheduledState() } else decode(opened)
        } catch (e: Exception) {
            keepUnreadable()
            ScheduledState()
        }
    }

    private fun keepUnreadable() {
        runCatching { file.copyTo(File(file.parentFile, file.name + ".unreadable"), overwrite = true) }
    }

    companion object {
        fun encode(state: ScheduledState): String = buildJsonObject {
            put("v", 1)
            put(
                "items",
                JsonArray(
                    state.items.map { m ->
                        buildJsonObject {
                            put("id", m.id)
                            put("profile", m.profile)
                            m.sessionId?.let { put("session", it) }
                            put("text", m.text)
                            put("due", m.dueAtMs)
                            put("at", m.createdAtMs)
                            put(
                                "files",
                                JsonArray(
                                    m.attachments.map { a ->
                                        buildJsonObject {
                                            put("name", a.displayName); put("image", a.image); put("mime", a.mime); put("path", a.path); put("key", a.key)
                                        }
                                    },
                                ),
                            )
                        }
                    },
                ),
            )
            put(
                "sent",
                JsonArray(
                    state.sent.map { o ->
                        buildJsonObject {
                            put("id", o.id)
                            put("profile", o.profile)
                            o.sessionId?.let { put("session", it) }
                            put("preview", o.preview)
                            put("due", o.dueAtMs)
                            put("sentAt", o.sentAtMs)
                            put("late", o.late)
                        }
                    },
                ),
            )
        }.toString()

        fun decode(text: String): ScheduledState {
            val root = GatewayJson.parseToJsonElement(text) as? JsonObject ?: return ScheduledState()
            val items = root.arr("items").orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val id = o.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val profile = o.str("profile")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                ScheduledMessage(
                    id = id,
                    profile = profile,
                    sessionId = o.str("session")?.takeIf { it.isNotBlank() },
                    text = o.str("text").orEmpty(),
                    attachments = o.arr("files").orEmpty().mapNotNull { f ->
                        val fo = f as? JsonObject ?: return@mapNotNull null
                        QueuedAttachment(
                            displayName = fo.str("name") ?: "datei", image = fo.bool("image") ?: false, mime = fo.str("mime") ?: "application/octet-stream",
                            path = fo.str("path") ?: return@mapNotNull null, key = fo.str("key") ?: return@mapNotNull null,
                        )
                    },
                    dueAtMs = o.long("due") ?: return@mapNotNull null,
                    createdAtMs = o.long("at") ?: 0L,
                )
            }
            val sent = root.arr("sent").orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                ScheduledOutcome(
                    id = o.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null,
                    profile = o.str("profile")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null,
                    sessionId = o.str("session")?.takeIf { it.isNotBlank() },
                    preview = o.str("preview").orEmpty(),
                    dueAtMs = o.long("due") ?: return@mapNotNull null,
                    sentAtMs = o.long("sentAt") ?: return@mapNotNull null,
                    late = o.bool("late") ?: false,
                )
            }
            return ScheduledState(items, sent)
        }
    }
}
