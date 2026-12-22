package app.kiro.data

import app.kiro.Draft
import app.kiro.attach.DraftAttachment
import app.kiro.protocol.GatewayJson
import app.kiro.protocol.arr
import app.kiro.protocol.str
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Where the composer drafts of one server are kept (agent -> draft). Never throws. */
interface DraftStorage {
    fun load(): Map<String, Draft>
    fun save(drafts: Map<String, Draft>)

    /** The server is removed: the file goes and nothing is written any more. */
    fun close()
}

/**
 * The composer drafts of one server, by agent. 0.14.3: they outlive the process (the app is closed by the system, or updated):
 * [run] reads what was stored and then writes every change a moment after the last key stroke. Without a storage they live as long
 * as the object.
 */
class DraftBook(private val storage: DraftStorage? = null) {
    private val flows = MutableStateFlow<Map<String, MutableStateFlow<Draft>>>(emptyMap())
    private val started = AtomicBoolean(false)

    @Synchronized
    fun of(profile: String): MutableStateFlow<Draft> =
        flows.value[profile] ?: MutableStateFlow(Draft()).also { flows.value = flows.value + (profile to it) }

    /** Reads the stored drafts, then follows the changes until cancelled. Does something once; call it off the main thread. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun run(settleMs: Long = SETTLE_MS) {
        val store = storage ?: return
        if (!started.compareAndSet(false, true)) return
        // Something may be in the composer already (shared into the app while it started): both stay.
        store.load().forEach { (profile, d) -> of(profile).update { cur -> if (cur.isEmpty) d else d + cur } }
        flows.flatMapLatest { m ->
            if (m.isEmpty()) flowOf(emptyMap())
            else combine(m.map { (p, f) -> f.map { p to it } }) { all -> all.filterNot { it.second.isEmpty }.toMap() }
        }.distinctUntilChanged().collectLatest { drafts ->
            delay(settleMs)
            store.save(drafts)
        }
    }

    /** Sign-out: nothing of the old account stays in the composer or on the disk. */
    fun clear() {
        flows.value.values.forEach { it.value = Draft() }
        storage?.save(emptyMap())
    }

    /** The server is removed. */
    fun forget() {
        clear()
        storage?.close()
    }

    companion object {
        const val SETTLE_MS = 300L
    }
}

/**
 * The drafts in one file, sealed with the Keystore key of the [SecureBox] like the offline queue, replaced atomically. Of an
 * attachment only the reference to its staged copy is stored; one whose copy is gone (cache cleaned) is left out when loading.
 */
class EncryptedDraftStorage(private val file: File, private val box: SecureBox) : DraftStorage {
    private var closed = false

    @Synchronized
    override fun load(): Map<String, Draft> = try {
        if (file.exists()) box.open(file.readText())?.let(::decode).orEmpty() else emptyMap()
    } catch (e: Exception) {
        emptyMap()
    }

    @Synchronized
    override fun save(drafts: Map<String, Draft>) {
        if (closed) return
        try {
            if (drafts.isEmpty()) {
                file.delete()
                return
            }
            val tmp = File(file.path + ".tmp")
            tmp.writeText(box.seal(encode(drafts)))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: Exception) {
            // Out of space or a Keystore hiccup: the draft in memory stays right, the next change tries again.
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        runCatching { file.delete() }
        runCatching { File(file.path + ".tmp").delete() }
    }

    companion object {
        fun encode(drafts: Map<String, Draft>): String = buildJsonObject {
            put("v", 1)
            put("drafts", JsonArray(drafts.map { (profile, d) ->
                buildJsonObject {
                    put("profile", profile)
                    put("text", d.text)
                    put("files", JsonArray(d.attachments.map { a ->
                        buildJsonObject {
                            put("id", a.id)
                            put("path", a.path)
                            put("name", a.displayName)
                            put("mime", a.mime)
                        }
                    }))
                }
            }))
        }.toString()

        fun decode(text: String): Map<String, Draft> {
            val root = GatewayJson.parseToJsonElement(text) as? JsonObject ?: return emptyMap()
            return root.arr("drafts").orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val profile = o.str("profile")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val files = o.arr("files").orEmpty().mapNotNull { f -> (f as? JsonObject)?.let(::attachment) }
                Draft(o.str("text").orEmpty(), files).takeUnless { it.isEmpty }?.let { profile to it }
            }.toMap()
        }

        private fun attachment(o: JsonObject): DraftAttachment? {
            val a = DraftAttachment(o.str("id") ?: return null, o.str("path") ?: return null, o.str("name") ?: return null, o.str("mime") ?: return null)
            return a.takeIf { it.file.isFile }
        }
    }
}
