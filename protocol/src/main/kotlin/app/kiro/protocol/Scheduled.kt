package app.kiro.protocol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/*
 * Scheduled messages (0.9.4): "Senden planen" on the send button. A message written now that goes to Kiro at a time the user
 * picked, also with the app closed. Pure JVM like the offline queue: the encrypted file, the alarm and the worker live in the app
 * module; this file holds what is stored, the rules for the time, and the words for it.
 *
 * Where a scheduled message lives: here, in its own list, until it is due. At that moment it moves into the offline queue
 * ([Outbox]) with [QueueStatus.FORCED] and [QueuedMessage.scheduledForMs] set, and from then on it is an ordinary queued
 * message: it waits for the connection, keeps its order and goes out by itself. So "offline at the time" needs no second mechanism,
 * and a scheduled message never blocks the ordinary ones before it is due.
 */

/** One message waiting for its time. [id] doubles as the gateway's submission id (like [QueuedMessage.id]). [sessionId] null = a new chat that did not exist yet. */
data class ScheduledMessage(
    val id: String,
    val profile: String,
    val sessionId: String?,
    val text: String,
    val attachments: List<QueuedAttachment>,
    val dueAtMs: Long,
    val createdAtMs: Long,
) {
    val conversation: String get() = conversationKey(sessionId)
}

/** What became of a scheduled message that has gone out: the list "Zuletzt gesendet" and the note "verspätet gesendet". */
data class ScheduledOutcome(
    val id: String,
    val profile: String,
    val sessionId: String?,
    /** The start of the text, enough to recognise it. */
    val preview: String,
    val dueAtMs: Long,
    val sentAtMs: Long,
    val late: Boolean,
)

/** Everything that is written to disk. */
data class ScheduledState(val items: List<ScheduledMessage> = emptyList(), val sent: List<ScheduledOutcome> = emptyList())

fun interface ScheduledStorage {
    fun save(state: ScheduledState)
}

/**
 * The list of scheduled messages, soonest first, and the last few that went out. In memory as [StateFlow]s (the UI watches them),
 * written through [storage] on a single background thread after every change. Nothing is written before [load] ran, so a change that
 * comes first never replaces the stored list with just itself.
 */
class ScheduledStore(
    private val storage: ScheduledStorage,
    private val writer: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "scheduled-writer").apply { isDaemon = true } },
) {
    private val lock = Any()
    private val _items = MutableStateFlow<List<ScheduledMessage>>(emptyList())
    private val _sent = MutableStateFlow<List<ScheduledOutcome>>(emptyList())
    private val _loaded = MutableStateFlow(false)

    /** Soonest first. */
    val items: StateFlow<List<ScheduledMessage>> = _items.asStateFlow()

    /** Newest first, at most [MAX_SENT]. */
    val sent: StateFlow<List<ScheduledOutcome>> = _sent.asStateFlow()

    /** The stored list has been read; whoever acts on "what is due" must wait for this (a start by the alarm is faster than the disk). */
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /** Merges what the storage held (call once, off the main thread); what was added in the meantime stays. */
    fun load(stored: ScheduledState) {
        synchronized(lock) {
            val have = _items.value.map { it.id }.toSet()
            _items.value = (stored.items.filter { it.id !in have } + _items.value).sortedBy { it.dueAtMs }
            val haveSent = _sent.value.map { it.id }.toSet()
            _sent.value = (_sent.value + stored.sent.filter { it.id !in haveSent }).sortedByDescending { it.sentAtMs }.take(MAX_SENT)
        }
        _loaded.value = true
        persist()
    }

    /** Adds [m]; false when its id is already there. */
    fun add(m: ScheduledMessage): Boolean {
        var added = false
        change { cur -> if (cur.any { it.id == m.id }) cur else { added = true; (cur + m).sortedBy { it.dueAtMs } } }
        return added
    }

    fun find(id: String): ScheduledMessage? = _items.value.firstOrNull { it.id == id }

    /** Takes the message out and returns it (null when it is not there). */
    fun remove(id: String): ScheduledMessage? {
        var out: ScheduledMessage? = null
        change { cur -> cur.filterNot { if (it.id == id) { out = it; true } else false } }
        return out
    }

    fun update(id: String, transform: (ScheduledMessage) -> ScheduledMessage) =
        change { cur -> cur.map { if (it.id == id) transform(it) else it }.sortedBy { it.dueAtMs } }

    /** Everything whose time has come, soonest first. */
    fun due(now: Long): List<ScheduledMessage> = _items.value.filter { it.dueAtMs <= now }

    /** The time of the next message, or null when nothing is planned. */
    fun nextDueAt(): Long? = _items.value.firstOrNull()?.dueAtMs

    fun countIn(profile: String, conversation: String): Int = _items.value.count { it.profile == profile && it.conversation == conversation }

    /** [id] has gone out. */
    fun recordSent(o: ScheduledOutcome) {
        synchronized(lock) { _sent.value = (listOf(o) + _sent.value.filter { it.id != o.id }).take(MAX_SENT) }
        persist()
    }

    fun clearSent() {
        synchronized(lock) { _sent.value = emptyList() }
        persist()
    }

    /** The new chat of [profile] now exists on the server: its scheduled messages belong to [sessionId]. */
    fun bindDraft(profile: String, sessionId: String) =
        change { cur -> cur.map { if (it.profile == profile && it.sessionId == null) it.copy(sessionId = sessionId) else it } }

    /** Sign-out (explicit): returns what was dropped so the caller can delete the files. */
    fun clear(): List<ScheduledMessage> {
        val dropped = _items.value
        synchronized(lock) { _sent.value = emptyList() }
        change { emptyList() }
        return dropped
    }

    private fun change(transform: (List<ScheduledMessage>) -> List<ScheduledMessage>) {
        synchronized(lock) {
            val next = transform(_items.value)
            if (next == _items.value) return
            _items.value = next
        }
        persist()
    }

    /** Waits until every change made so far is on disk (before the files of a removed server are deleted, so no late write brings one back). */
    fun sync(timeoutMs: Long = 2_000): Boolean {
        val done = java.util.concurrent.CountDownLatch(1)
        writer.execute { done.countDown() }
        return done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun persist() {
        if (!_loaded.value) return
        val snapshot = synchronized(lock) { ScheduledState(_items.value, _sent.value) }
        writer.execute { runCatching { storage.save(snapshot) } }
    }

    companion object {
        const val MAX_SENT = 20
    }
}

/** The rules for the time. */
object SchedulePolicy {
    /** A message that goes out later than this after its time counts as "verspätet gesendet" (an inexact alarm may be a few minutes off, that is no delay). */
    const val LATE_AFTER_MS = 5 * 60_000L

    /** A time in the past (or this very moment) is refused. */
    fun isAllowed(dueAtMs: Long, nowMs: Long): Boolean = dueAtMs > nowMs

    fun isLate(dueAtMs: Long, sentAtMs: Long): Boolean = sentAtMs - dueAtMs > LATE_AFTER_MS

    enum class Quick { IN_ONE_HOUR, TODAY_MORNING, TODAY_EVENING, TOMORROW_MORNING }

    data class QuickOption(val kind: Quick, val atMs: Long)

    private val MORNING = LocalTime.of(8, 0)
    private val EVENING = LocalTime.of(20, 0)

    /** The shortcuts offered now: always "in 1 Stunde" and "morgen 8:00"; "heute 8:00" and "heute Abend 20:00" while they are still ahead. */
    fun quickOptions(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): List<QuickOption> {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        fun at(day: LocalDate, t: LocalTime) = day.atTime(t).atZone(zone).toInstant().toEpochMilli()
        val today = now.toLocalDate()
        val out = mutableListOf<QuickOption>()
        // Whole minutes: a time picked from a list should read like one ("14:07"), not "14:07:42".
        out += QuickOption(Quick.IN_ONE_HOUR, nowMs - nowMs % 60_000 + 60 * 60_000)
        at(today, MORNING).takeIf { it > nowMs }?.let { out += QuickOption(Quick.TODAY_MORNING, it) }
        at(today, EVENING).takeIf { it > nowMs }?.let { out += QuickOption(Quick.TODAY_EVENING, it) }
        out += QuickOption(Quick.TOMORROW_MORNING, at(today.plusDays(1), MORNING))
        return out
    }

    /** The date and clock time of a picked day (milliseconds of that day at 00:00 UTC, as the date picker gives it) and time. */
    fun combine(pickedDayUtcMs: Long, hour: Int, minute: Int, zone: ZoneId = ZoneId.systemDefault()): Long {
        val day = Instant.ofEpochMilli(pickedDayUtcMs).atZone(ZoneId.of("UTC")).toLocalDate()
        return day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    }
}

/** The words for a time: typed texts, the app puts them into the chosen language. */
object ScheduleText {
    private val DAYS = listOf(MsgId.DAY_MON, MsgId.DAY_TUE, MsgId.DAY_WED, MsgId.DAY_THU, MsgId.DAY_FRI, MsgId.DAY_SAT, MsgId.DAY_SUN)

    fun clock(atMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(atMs).atZone(zone)
        return "%02d:%02d".format(t.hour, t.minute)
    }

    /** "today 20:00", "tomorrow 08:00", "Wed, 10.12. 08:00" (the year is added when it is not this one). */
    fun whenLabel(atMs: Long, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): UiText {
        val t = Instant.ofEpochMilli(atMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val day = t.toLocalDate()
        val clock = clock(atMs, zone)
        return when (day) {
            today -> msg(MsgId.WHEN_TODAY, clock)
            today.plusDays(1) -> msg(MsgId.WHEN_TOMORROW, clock)
            today.minusDays(1) -> msg(MsgId.WHEN_YESTERDAY, clock)
            else -> {
                val dow = msg(DAYS[day.dayOfWeek.value - 1])
                if (day.year != today.year) msg(MsgId.WHEN_DATE_YEAR, dow, day.dayOfMonth, day.monthValue, day.year, clock)
                else msg(MsgId.WHEN_DATE, dow, day.dayOfMonth, day.monthValue, clock)
            }
        }
    }

    /** The line under a waiting bubble in the chat. */
    fun waiting(m: ScheduledMessage, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): UiText = msg(MsgId.SCHEDULED_FOR, whenLabel(m.dueAtMs, nowMs, zone))

    /** The note on a message that went out: on time or late. */
    fun sentNote(dueAtMs: Long, sentAtMs: Long, late: Boolean, zone: ZoneId = ZoneId.systemDefault()): UiText =
        if (late) msg(MsgId.SCHEDULED_SENT_LATE, whenLabel(dueAtMs, sentAtMs, zone), clock(sentAtMs, zone))
        else msg(MsgId.SCHEDULED_SENT, whenLabel(dueAtMs, sentAtMs, zone))

    /** The picked time is already over. */
    val PAST: UiText = msg(MsgId.SCHEDULE_PAST)

    /** A "/" command cannot be planned. */
    val COMMAND: UiText = msg(MsgId.SCHEDULE_COMMAND)
}
