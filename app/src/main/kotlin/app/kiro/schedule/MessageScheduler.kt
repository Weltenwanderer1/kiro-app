package app.kiro.schedule

import app.kiro.i18n.Lang
import app.kiro.R
import app.kiro.protocol.Outbox
import app.kiro.protocol.OutboxFiles
import app.kiro.protocol.OutgoingAttachment
import app.kiro.protocol.QueueStatus
import app.kiro.protocol.QueuedMessage
import app.kiro.protocol.SchedulePolicy
import app.kiro.protocol.ScheduledMessage
import app.kiro.protocol.ScheduledStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/** What Android is asked to do for a scheduled message; the real one is [AndroidScheduleBackend], tests record calls. */
interface ScheduleBackend {
    /** Exact alarms are allowed (Android 12+: the user's permission "Wecker & Erinnerungen"). */
    fun canScheduleExact(): Boolean

    /**
     * Makes sure the app is woken at [atMs] (null: nothing is planned any more). Exact when [canScheduleExact], else an alarm that
     * Android may move by a few minutes, in both cases with a second trigger behind it (the safety net).
     */
    fun arm(atMs: Long?)

    /** Delivery behind the alarm: runs as soon as there is a network, also with the app closed, and again later if it did not get through. */
    fun requestDelivery()
}

/**
 * "Senden planen" without Android in it (0.9.4): puts messages on the list, moves the ones that are due into the offline queue, and
 * keeps the alarm pointed at the next one. All the calls are cheap; the work that needs a connection happens in the offline queue.
 *
 * The one rule that matters: a message is never off the list before it is safe in the queue ([Outbox.sync]), so a crash or a killed
 * process at the wrong moment can send a message twice at worst (the gateway recognises the id), never lose it.
 */
class MessageScheduler(
    private val store: ScheduledStore,
    private val outbox: Outbox,
    private val files: OutboxFiles,
    private val backend: () -> ScheduleBackend,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val syncTimeoutMs: Long = 4_000,
) {
    sealed interface Result {
        /** [exact]: the alarm is exact; false means "about" (Android may move it by a few minutes). */
        data class Done(val message: ScheduledMessage, val exact: Boolean) : Result
        data object Past : Result
        data class Failed(val text: String) : Result
    }

    private val lock = Any()

    suspend fun schedule(profile: String, sessionId: String?, text: String, attachments: List<OutgoingAttachment>, dueAtMs: Long): Result {
        val clean = text.trim()
        if (clean.isEmpty() && attachments.isEmpty()) return Result.Failed(Lang.s(R.string.sys_sched_nothing_to_send))
        if (!SchedulePolicy.isAllowed(dueAtMs, clock())) return Result.Past
        val id = newId()
        val stored = try {
            if (attachments.isEmpty()) emptyList() else files.stash(id, attachments)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { files.delete(id) }
            return Result.Failed(Lang.s(R.string.sys_sched_attachments_failed))
        }
        val m = ScheduledMessage(id, profile, sessionId, clean, stored, dueAtMs, clock())
        store.add(m)
        rearm()
        return Result.Done(m, backend().canScheduleExact())
    }

    /** "Zeit ändern". */
    fun reschedule(id: String, dueAtMs: Long): Result {
        if (!SchedulePolicy.isAllowed(dueAtMs, clock())) return Result.Past
        if (store.find(id) == null) return Result.Failed(Lang.s(R.string.sys_sched_no_longer))
        store.update(id) { it.copy(dueAtMs = dueAtMs) }
        rearm()
        return Result.Done(store.find(id) ?: return Result.Failed(Lang.s(R.string.sys_sched_no_longer)), backend().canScheduleExact())
    }

    /** "Löschen": gone, with its files. False when it was not there any more (it may just have gone out). */
    fun delete(id: String): Boolean {
        val m = store.remove(id) ?: return false
        runCatching { files.delete(m.id) }
        rearm()
        return true
    }

    /** "Bearbeiten": off the list and handed back (text and files); the files stay until the caller calls [releaseFiles]. */
    fun take(id: String): ScheduledMessage? = store.remove(id)?.also { rearm() }

    fun releaseFiles(id: String) {
        runCatching { files.delete(id) }
    }

    /** "Jetzt senden": into the offline queue as an ordinary message, in the chat it was planned for. */
    suspend fun sendNow(id: String): Boolean {
        val m = store.find(id) ?: return false
        val queued = QueuedMessage(m.id, m.profile, m.sessionId, m.text, m.attachments, clock(), QueueStatus.FORCED)
        if (!handOver(listOf(queued to m.id))) return false
        rearm()
        return true
    }

    /**
     * Everything whose time has come moves into the offline queue, forced (never "too old": the wait was the user's wish) and marked with
     * the planned time, so the delivery knows whether it was late. Returns what moved.
     */
    suspend fun fireDue(): List<ScheduledMessage> {
        val due = store.due(clock())
        if (due.isEmpty()) return emptyList()
        val now = clock()
        val moved = due.map { m ->
            QueuedMessage(m.id, m.profile, m.sessionId, m.text, m.attachments, now, QueueStatus.FORCED, scheduledForMs = m.dueAtMs) to m.id
        }
        if (!handOver(moved)) return emptyList()
        rearm() // the alarm for what is due is done with: it points at the next message, or is cancelled
        return due
    }

    /** Queue first, safe on disk, then off the list. */
    private suspend fun handOver(items: List<Pair<QueuedMessage, String>>): Boolean = withContext(io) {
        synchronized(lock) {
            items.forEach { (q, _) -> outbox.add(q) }
            // Not on disk in time: the messages stay on the list and the next try (alarm, safety net, app start) moves them again.
            if (!outbox.sync(syncTimeoutMs)) return@synchronized false
            items.forEach { (_, id) -> store.remove(id) }
            true
        }
    }

    /** Points the alarm at the next message. One that is overdue (a move that failed) is tried again in half a minute, not in a loop. */
    fun rearm() {
        val next = store.nextDueAt()
        val now = clock()
        backend().arm(if (next == null) null else if (next <= now) now + RETRY_MS else next)
    }

    /** True while a message that came from the schedule still waits in the offline queue and nothing is wrong with it. */
    fun hasUndelivered(): Boolean = outbox.items.value.any { it.scheduledForMs != null && it.error == null }

    fun clearAll(): List<ScheduledMessage> {
        val dropped = store.clear()
        dropped.forEach { runCatching { files.delete(it.id) } }
        backend().arm(null)
        return dropped
    }

    companion object {
        const val RETRY_MS = 30_000L
    }
}
