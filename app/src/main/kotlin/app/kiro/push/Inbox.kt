package app.kiro.push

import app.kiro.protocol.GatewayJson
import app.kiro.protocol.arr
import app.kiro.protocol.bool
import app.kiro.protocol.long
import app.kiro.protocol.str
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** One message of the "Mitteilungen" inbox. [time] is epoch seconds. */
data class InboxItem(
    val id: String,
    val time: Long,
    val title: String,
    val message: String,
    val priority: Int,
    val read: Boolean = false,
    /** Phone actions (0.4): how the action ended up ([app.kiro.actions.ActionStatus.code]); null for a plain message. */
    val status: String? = null,
    /** Phone actions: when a waiting action runs out (epoch seconds), 0 = never. */
    val expires: Long = 0L,
    /** ntfy tags (lower case). `bericht` = a report of a cron job (0.5): small report symbol and the "Berichte" filter. */
    val tags: List<String> = emptyList(),
    /** 0.11: the server the message came from (set by the [Inbox] that holds it; not stored: every server has its own file). */
    val server: String = "",
) {
    val isReport: Boolean get() = REPORT_TAG in tags

    companion object {
        const val REPORT_TAG = "bericht"
    }
}

fun interface InboxStorage {
    fun save(items: List<InboxItem>)
}

/** The inbox file in the app's private storage, replaced atomically (tmp + rename), so a kill never leaves half a file. */
class FileInboxStorage(private val file: File) : InboxStorage {
    override fun save(items: List<InboxItem>) {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(encode(items))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: Exception) {
            // Out of space or similar: the in-memory inbox stays right, the next change tries again.
        }
    }

    /** Empty on a missing or damaged file; never throws. */
    fun load(): List<InboxItem> = try {
        if (file.exists()) decode(file.readText()) else emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    companion object {
        fun encode(items: List<InboxItem>): String = buildJsonObject {
            put("v", 1)
            put(
                "items",
                JsonArray(
                    items.map {
                        buildJsonObject {
                            put("id", it.id)
                            put("time", it.time)
                            put("title", it.title)
                            put("message", it.message)
                            put("priority", it.priority)
                            put("read", it.read)
                            it.status?.let { s -> put("status", s) }
                            if (it.expires > 0) put("expires", it.expires)
                            if (it.tags.isNotEmpty()) put("tags", JsonArray(it.tags.map { t -> JsonPrimitive(t) }))
                        }
                    },
                ),
            )
        }.toString()

        fun decode(text: String): List<InboxItem> {
            val root = GatewayJson.parseToJsonElement(text) as? JsonObject ?: return emptyList()
            return root.arr("items").orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val id = o.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                InboxItem(
                    id = id,
                    time = o.long("time") ?: 0L,
                    title = o.str("title") ?: "Kiro",
                    message = o.str("message").orEmpty(),
                    priority = (o.long("priority")?.toInt() ?: 3).coerceIn(1, 5),
                    read = o.bool("read") ?: false,
                    status = o.str("status")?.takeIf { it.isNotBlank() },
                    expires = o.long("expires") ?: 0L,
                    tags = o.arr("tags").orEmpty().mapNotNull { t -> (t as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.lowercase() },
                )
            }
        }
    }
}

/**
 * The local message list: newest first, at most [maxItems] and [maxAgeDays] old. Lives in memory as a [StateFlow]
 * (the UI watches it) and is written through [storage] on a single background thread, never on the caller's.
 */
class Inbox(
    private val storage: InboxStorage,
    private val clock: () -> Long = System::currentTimeMillis,
    private val writer: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "inbox-writer").apply { isDaemon = true } },
    private val maxItems: Int = MAX_ITEMS,
    private val maxAgeDays: Int = MAX_AGE_DAYS,
    /** 0.11: the id of the server this inbox belongs to; every item in it carries it. */
    private val server: String = "",
) {
    private val lock = Any()
    private val _items = MutableStateFlow<List<InboxItem>>(emptyList())
    val items: StateFlow<List<InboxItem>> = _items.asStateFlow()

    private val _unread = MutableStateFlow(0)
    val unread: StateFlow<Int> = _unread.asStateFlow()

    /** Nothing is written before [load] ran: a message that arrives first must not replace the file with just itself. */
    @Volatile private var loaded = false

    /** Merges what the file held (call once, off the main thread). Items that arrived in the meantime stay. */
    fun load(stored: List<InboxItem>) {
        change(save = false) { cur ->
            val have = cur.map { it.id }.toSet()
            cur + stored.filter { it.id !in have }
        }
        loaded = true
        val snapshot = _items.value
        writer.execute { runCatching { storage.save(snapshot) } }
    }

    /** Waits until every change made so far is on disk (before the files of a removed server are deleted, so no late write brings one back). */
    fun sync(timeoutMs: Long = 2_000): Boolean {
        val done = java.util.concurrent.CountDownLatch(1)
        writer.execute { done.countDown() }
        return done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** Adds [m]; false when its id is already in the inbox (a replay). */
    fun add(m: NtfyMessage): Boolean {
        var added = false
        change { cur ->
            if (cur.any { it.id == m.id }) cur
            else {
                added = true
                cur + InboxItem(m.id, m.time, m.title ?: "Kiro", m.message, m.priority, tags = m.tags)
            }
        }
        return added
    }

    /** Phone actions: adds the entry, or replaces the one with the same id (its state changed). */
    fun put(item: InboxItem) = change { cur -> cur.filterNot { it.id == item.id } + item }

    /** Phone actions: changes one entry in place (the action ran, was declined, ran out). Unknown id: nothing. */
    fun update(id: String, transform: (InboxItem) -> InboxItem) = change { cur -> cur.map { if (it.id == id) transform(it) else it } }

    fun markRead(id: String) = change { cur -> cur.map { if (it.id == id && !it.read) it.copy(read = true) else it } }
    fun markAllRead() = change { cur -> cur.map { if (it.read) it else it.copy(read = true) } }
    fun delete(id: String) = change { cur -> cur.filterNot { it.id == id } }

    /** Sign-out: nothing of the old account stays on the phone. */
    fun clear() = change { emptyList() }

    fun find(id: String): InboxItem? = _items.value.firstOrNull { it.id == id }

    private fun change(save: Boolean = true, transform: (List<InboxItem>) -> List<InboxItem>) {
        val snapshot: List<InboxItem>
        synchronized(lock) {
            val oldest = clock() - maxAgeDays * DAY_MS
            val next = transform(_items.value)
                .filter { it.time * 1000 >= oldest }
                .sortedByDescending { it.time }
                .take(maxItems)
                .map { if (it.server == server) it else it.copy(server = server) }
            if (next == _items.value) return
            _items.value = next
            _unread.value = next.count { !it.read }
            snapshot = next
        }
        if (save && loaded) writer.execute { runCatching { storage.save(snapshot) } }
    }

    companion object {
        const val MAX_ITEMS = 100
        const val MAX_AGE_DAYS = 14
        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
