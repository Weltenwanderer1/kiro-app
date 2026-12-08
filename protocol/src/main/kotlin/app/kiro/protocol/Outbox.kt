package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/*
 * Offline queue (0.5): a message written without a connection to the gateway is kept, not dropped, and goes out by itself
 * when the connection is back. Pure JVM: the encrypted storage and the files live in the app module behind [OutboxStorage]
 * and [OutboxFiles], the delivery is done by the [ChatController] of the contact.
 */

/** Where a queued message stands. */
enum class QueueStatus {
    /** Goes out by itself as soon as there is a connection. */
    WAITING,

    /** Older than [Outbox.MAX_AUTO_AGE_MS]: not sent without asking ("Noch senden?"). Blocks the messages behind it. */
    ASK,

    /** The user said "send" (also for one that was too old): goes out whatever its age. */
    FORCED,
}

/** A file of a queued message in private, encrypted storage. [path] and [key] are opaque to this module. */
data class QueuedAttachment(val displayName: String, val image: Boolean, val mime: String, val path: String, val key: String)

/**
 * One queued message. [id] is the local id and doubles as the gateway's submission id, so a message that went out but was
 * not yet removed from the queue (process killed in between) is recognised by the server and does not run twice.
 * [sessionId] null = a new chat that does not exist on the server yet.
 */
data class QueuedMessage(
    val id: String,
    val profile: String,
    val sessionId: String?,
    val text: String,
    val attachments: List<QueuedAttachment>,
    val createdAtMs: Long,
    val status: QueueStatus = QueueStatus.WAITING,
    /** Why the last try was refused by the server (short German text); null while it just waits for the connection. */
    val error: String? = null,
    /**
     * 0.9.4: the time the user planned this message for ("Senden planen"); null for an ordinary queued message. Such a message is
     * [QueueStatus.FORCED] from the moment it is due: it is never held back for its age, because the wait was the user's wish.
     */
    val scheduledForMs: Long? = null,
) {
    /** Messages of one conversation keep their order; different conversations do not wait for each other. */
    val conversation: String get() = conversationKey(sessionId)
}

/** All messages written into a chat that does not exist yet share one conversation per contact. */
const val DRAFT_CONVERSATION = "draft"

fun conversationKey(sessionId: String?): String = sessionId ?: DRAFT_CONVERSATION

fun interface OutboxStorage {
    fun save(items: List<QueuedMessage>)
}

/** Encrypted copies of the attachments of queued messages (the app module's job: files, key wrapping). */
interface OutboxFiles {
    /** Stores [attachments] of message [messageId]; throws when that is not possible (then nothing stays behind). */
    suspend fun stash(messageId: String, attachments: List<OutgoingAttachment>): List<QueuedAttachment>

    /** Reads one back for sending. Throws when the file is gone or unreadable. */
    suspend fun load(a: QueuedAttachment): OutgoingAttachment

    /** Removes everything stored for [messageId]. */
    fun delete(messageId: String)

    /** Sign-out: nothing of the old account stays. */
    fun deleteAll()
}

/**
 * The queue itself: newest last, in memory as a [StateFlow] (the UI watches it), written through [storage] on a single
 * background thread after every change. Nothing is written before [load] ran, so a message that arrives first never
 * replaces the stored queue with just itself.
 */
class Outbox(
    private val storage: OutboxStorage,
    private val writer: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "outbox-writer").apply { isDaemon = true } },
) {
    private val lock = Any()
    private val _items = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val items: StateFlow<List<QueuedMessage>> = _items.asStateFlow()

    @Volatile private var loaded = false
    private val loadedLatch = java.util.concurrent.CountDownLatch(1)

    /** Merges what the storage held (call once, off the main thread); what was queued in the meantime stays behind it. */
    fun load(stored: List<QueuedMessage>) {
        change(save = false) { cur ->
            val have = cur.map { it.id }.toSet()
            stored.filter { it.id !in have } + cur
        }
        loaded = true
        val snapshot = _items.value
        writer.execute { runCatching { storage.save(snapshot) } }
        loadedLatch.countDown()
    }

    /** Waits until [load] ran (the stored queue is in memory). False after [timeoutMs]. Call off the main thread. */
    fun awaitLoaded(timeoutMs: Long = 5_000): Boolean = loadedLatch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    /**
     * Waits until every change made so far is on disk (0.9.4: a scheduled message may only leave its own list once it is safe here).
     * False when the queue was never loaded or the disk did not answer within [timeoutMs]. Call off the main thread.
     */
    fun sync(timeoutMs: Long = 4_000): Boolean {
        val start = System.nanoTime()
        if (!loadedLatch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) return false
        val done = java.util.concurrent.CountDownLatch(1)
        writer.execute { done.countDown() }
        val left = timeoutMs - (System.nanoTime() - start) / 1_000_000
        return done.await(left.coerceAtLeast(1), java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** Appends [m]; false when its id is already queued. */
    fun add(m: QueuedMessage): Boolean {
        var added = false
        change { cur ->
            if (cur.any { it.id == m.id }) cur else { added = true; cur + m }
        }
        return added
    }

    fun find(id: String): QueuedMessage? = _items.value.firstOrNull { it.id == id }

    /** Takes the message out of the queue and returns it (null when it is not there). */
    fun remove(id: String): QueuedMessage? {
        var out: QueuedMessage? = null
        change { cur -> cur.filterNot { if (it.id == id) { out = it; true } else false } }
        return out
    }

    fun update(id: String, transform: (QueuedMessage) -> QueuedMessage) =
        change { cur -> cur.map { if (it.id == id) transform(it) else it } }

    /** The new chat of [profile] now exists on the server: its queued messages belong to [sessionId]. */
    fun bindDraft(profile: String, sessionId: String) =
        change { cur -> cur.map { if (it.profile == profile && it.sessionId == null) it.copy(sessionId = sessionId) else it } }

    /** Sign-out (explicit): returns what was dropped so the caller can delete the files. */
    fun clear(): List<QueuedMessage> {
        val dropped = _items.value
        change { emptyList() }
        return dropped
    }

    private fun change(save: Boolean = true, transform: (List<QueuedMessage>) -> List<QueuedMessage>) {
        val snapshot: List<QueuedMessage>
        synchronized(lock) {
            val next = transform(_items.value)
            if (next == _items.value) return
            _items.value = next
            snapshot = next
        }
        if (save && loaded) writer.execute { runCatching { storage.save(snapshot) } }
    }

    companion object {
        /** Older than this is not sent without asking: the thing it was about may be long over. */
        const val MAX_AUTO_AGE_MS = 12L * 60 * 60 * 1000
    }
}

/** What came of one delivery. */
sealed interface DeliveryResult {
    /** Accepted by the gateway (and already removed from the queue by the deliverer). */
    data object Sent : DeliveryResult

    /** No connection (or it broke on the way): stay in the queue, try again. */
    data object Offline : DeliveryResult

    /** The gateway or the attachment refused: stay in the queue, [text] says why. */
    data class Failed(val text: String) : DeliveryResult
}

/**
 * Sends the queue of one contact. A pass walks every conversation in order; a message that cannot go out stops *that*
 * conversation (nothing behind it overtakes it) and the next pass comes after a backoff, or at once when the connection
 * came back or the user asked. Messages that are too old are not sent but handed to the user ([QueueStatus.ASK]).
 */
class OutboxDrain(
    private val profile: String,
    private val outbox: Outbox,
    private val scope: CoroutineScope,
    private val connected: () -> Boolean,
    private val clock: () -> Long,
    private val deliver: suspend (QueuedMessage) -> DeliveryResult,
    /** Called after a pass with the number of messages that went out in it. */
    private val onSent: (Int) -> Unit = {},
    private val backoffMs: List<Long> = listOf(5_000, 15_000, 60_000, 300_000),
) {
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    private val resetBackoff = AtomicBoolean(false)
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { run() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** Try now. [reset]: the connection is back or the user asked, so the backoff ladder starts again. */
    fun kick(reset: Boolean = false) {
        if (reset) resetBackoff.set(true)
        kicks.trySend(Unit)
    }

    private suspend fun run() {
        var failures = 0
        while (true) {
            if (failures == 0) kicks.receive() else withTimeoutOrNull(backoffMs[(failures - 1).coerceAtMost(backoffMs.lastIndex)]) { kicks.receive() }
            if (resetBackoff.getAndSet(false)) failures = 0
            if (!connected()) continue
            val pass = pass()
            failures = if (pass.failed) failures + 1 else 0
            if (pass.sent > 0) {
                try { onSent(pass.sent) } catch (e: CancellationException) { throw e } catch (e: Exception) { /* a notice that fails is not worth the queue */ }
            }
        }
    }

    private class Pass(val sent: Int, val failed: Boolean)

    private suspend fun pass(): Pass {
        var sent = 0
        var failed = false
        val mine = outbox.items.value.filter { it.profile == profile }
        for ((_, group) in mine.groupBy { it.conversation }) {
            for (snapshot in group) {
                // Fresh copy: the user may have discarded or edited it, and an earlier send in this pass may have bound the draft.
                val m = outbox.find(snapshot.id) ?: continue
                when (m.status) {
                    QueueStatus.ASK -> break
                    QueueStatus.WAITING -> if (clock() - m.createdAtMs > Outbox.MAX_AUTO_AGE_MS) {
                        outbox.update(m.id) { it.copy(status = QueueStatus.ASK, error = null) }
                        break
                    }
                    QueueStatus.FORCED -> Unit
                }
                when (val r = deliver(m)) {
                    DeliveryResult.Sent -> sent++
                    DeliveryResult.Offline -> { failed = true; break }
                    is DeliveryResult.Failed -> {
                        outbox.update(m.id) { it.copy(error = r.text) }
                        failed = true
                        break
                    }
                }
            }
        }
        return Pass(sent, failed)
    }
}
