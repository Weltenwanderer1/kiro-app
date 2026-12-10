package app.kiro.outbox

import app.kiro.attach.DraftAttachment
import app.kiro.data.SecureBox
import app.kiro.protocol.GatewayJson
import app.kiro.protocol.OutboxFiles
import app.kiro.protocol.OutboxStorage
import app.kiro.protocol.OutgoingAttachment
import app.kiro.protocol.QueueStatus
import app.kiro.protocol.QueuedAttachment
import app.kiro.protocol.QueuedMessage
import app.kiro.protocol.arr
import app.kiro.protocol.bool
import app.kiro.protocol.long
import app.kiro.protocol.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The offline queue on disk: the list of messages (texts, ids, ages) as one blob sealed with the Keystore key of the
 * [SecureBox] (the pattern of the session cookies), replaced atomically. No queue = no file. Never throws.
 */
class EncryptedOutboxStorage(private val file: File, private val box: SecureBox) : OutboxStorage {
    @Synchronized
    override fun save(items: List<QueuedMessage>) {
        try {
            if (items.isEmpty()) {
                file.delete()
                return
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(box.seal(encode(items)))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: Exception) {
            // Out of space or a Keystore hiccup: the in-memory queue stays right, the next change tries again.
        }
    }

    /** Empty on a missing, damaged or unreadable file (key gone after a restore): treated as an empty queue. */
    @Synchronized
    fun load(): List<QueuedMessage> = try {
        if (file.exists()) box.open(file.readText())?.let(::decode).orEmpty() else emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    companion object {
        fun encode(items: List<QueuedMessage>): String = buildJsonObject {
            put("v", 1)
            put(
                "items",
                JsonArray(
                    items.map { m ->
                        buildJsonObject {
                            put("id", m.id)
                            put("profile", m.profile)
                            m.sessionId?.let { put("session", it) }
                            put("text", m.text)
                            put("at", m.createdAtMs)
                            put("status", m.status.name)
                            m.error?.let { put("error", app.kiro.protocol.UiText.encode(it)) }
                            m.scheduledForMs?.let { put("due", it) }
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
        }.toString()

        fun decode(text: String): List<QueuedMessage> {
            val root = GatewayJson.parseToJsonElement(text) as? JsonObject ?: return emptyList()
            return root.arr("items").orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val id = o.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val profile = o.str("profile")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                QueuedMessage(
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
                    createdAtMs = o.long("at") ?: 0L,
                    status = runCatching { QueueStatus.valueOf(o.str("status").orEmpty()) }.getOrDefault(QueueStatus.WAITING),
                    error = app.kiro.protocol.UiText.decode(o.str("error")?.takeIf { it.isNotBlank() }),
                    scheduledForMs = o.long("due"),
                )
            }
        }
    }
}

/**
 * Files of queued messages in the app's private storage. Every file is encrypted (AES-256-GCM) with its own random key;
 * the key is wrapped by the Keystore key of the [SecureBox] and lives in the queue entry. Whoever copies the files off the
 * phone gets nothing readable, and the files are useless without the queue list.
 *
 * The shared content of `ShareActivity` and the picked files arrive here as the [OutgoingAttachment] the chat would have sent:
 * the original URI is not needed (its permission may be gone by the time the connection is back).
 */
class EncryptedOutboxFiles(
    private val root: File,
    private val box: SecureBox,
    /** Where "Bearbeiten" puts a file back as a draft attachment (the staging folder of [app.kiro.attach.AttachmentReader]). */
    private val stagingDir: File,
    private val random: SecureRandom = SecureRandom(),
) : OutboxFiles {

    override suspend fun stash(messageId: String, attachments: List<OutgoingAttachment>): List<QueuedAttachment> = withContext(Dispatchers.IO) {
        val dir = dirOf(messageId)
        try {
            dir.mkdirs()
            attachments.mapIndexed { i, a ->
                val (bytes, mime) = decodeOutgoing(a)
                val key = ByteArray(32).also(random::nextBytes)
                val iv = ByteArray(12).also(random::nextBytes)
                val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
                File(dir, "$i.enc").writeBytes(iv + c.doFinal(bytes))
                QueuedAttachment(a.displayName, a is OutgoingAttachment.Image, mime, "${dir.name}/$i.enc", box.seal(Base64.getEncoder().encodeToString(key)))
            }
        } catch (e: Throwable) {
            dir.deleteRecursively()
            throw e
        }
    }

    override suspend fun load(a: QueuedAttachment): OutgoingAttachment = withContext(Dispatchers.IO) {
        val bytes = decrypt(a)
        val b64 = Base64.getEncoder().encodeToString(bytes)
        if (a.image) OutgoingAttachment.Image(a.displayName, b64) else OutgoingAttachment.File(a.displayName, "data:${a.mime};base64,$b64")
    }

    /** "Bearbeiten": a plain copy in the staging folder, as if the user had just picked it. */
    suspend fun restore(a: QueuedAttachment): DraftAttachment = withContext(Dispatchers.IO) {
        val bytes = decrypt(a)
        val id = UUID.randomUUID().toString()
        val dir = File(stagingDir, id).apply { mkdirs() }
        val target = File(dir, a.displayName.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").ifBlank { "datei" })
        target.writeBytes(bytes)
        DraftAttachment(id, target.absolutePath, target.name, a.mime)
    }

    override fun delete(messageId: String) {
        runCatching { dirOf(messageId).deleteRecursively() }
    }

    override fun deleteAll() {
        runCatching { root.deleteRecursively() }
    }

    private fun dirOf(messageId: String) = File(root, messageId.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "x" })

    private fun decrypt(a: QueuedAttachment): ByteArray {
        // The path comes from our own queue file, but never let it leave the queue folder.
        val file = File(root, a.path).canonicalFile
        require(file.path.startsWith(root.canonicalPath + File.separator)) { "Pfad außerhalb der Warteschlange" }
        val key = Base64.getDecoder().decode(box.open(a.key) ?: error("Schlüssel nicht lesbar"))
        val raw = file.readBytes()
        require(raw.size > 12) { "Datei beschädigt" }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12)) }
        return c.doFinal(raw, 12, raw.size - 12)
    }

    private fun decodeOutgoing(a: OutgoingAttachment): Pair<ByteArray, String> = when (a) {
        is OutgoingAttachment.Image -> Base64.getDecoder().decode(a.base64) to "image/jpeg"
        is OutgoingAttachment.File -> {
            val head = a.dataUrl.substringBefore(',', "")
            val mime = head.removePrefix("data:").substringBefore(';').ifBlank { "application/octet-stream" }
            Base64.getDecoder().decode(a.dataUrl.substringAfter(',')) to mime
        }
    }
}
