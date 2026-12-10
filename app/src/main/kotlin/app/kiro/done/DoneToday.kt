package app.kiro.done

import app.kiro.i18n.text
import app.kiro.protocol.SessionRow
import app.kiro.push.TurnTracker
import java.time.Instant
import java.time.ZoneId

/**
 * One card of the bell „Heute erledigt“ (0.9.6): a conversation of the app in which the agent has finished answering today.
 * [doneAtMs] is when the answer was finished; [isNew] = the user has not looked at the conversation since.
 */
data class DoneEntry(
    val profile: String,
    val sessionId: String,
    val title: String,
    /** First line of the reply, notification-sized. Lives in memory only, never on the disk. */
    val firstLine: String,
    val doneAtMs: Long,
    val isNew: Boolean,
) {
    val key: String get() = "$profile:$sessionId"
}

/** The bell as the screen shows it: new entries first, the badge counts [unseen]. */
data class DoneList(val entries: List<DoneEntry> = emptyList()) {
    val unseen: Int get() = entries.count { it.isNew }
}

/**
 * A turn that was seen ending while the app was running ([DoneBell.turnFinished]); it shows at once, without waiting for the next
 * load of the list. The list row takes over as soon as it has the conversation.
 */
data class DoneNote(val profile: String, val sessionId: String, val title: String, val firstLine: String, val atMs: Long)

/**
 * Which conversations are „Heute erledigt“. Plain logic, no Android, no clock of its own (the caller passes [nowMs] and [zone]).
 *
 * A picker row counts when it is an own conversation (source local/gui or none: Telegram is read in Telegram, cron runs are reports),
 * is not running, has a last reply and its last activity lies today in local time. It is new while the user has not looked at the
 * conversation since that activity. At midnight (local) the list is empty: yesterday's rows no longer count.
 */
object DoneToday {
    fun startOfDay(nowMs: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()

    fun nextMidnight(nowMs: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    /** The row's own answer time in ms, or null when it does not count as an answer of an own conversation. */
    fun doneAtMs(row: SessionRow): Long? {
        if (!row.isOwn || row.running || row.lastReply.isNullOrBlank()) return null
        val at = row.lastActiveAt ?: return null
        return (at * 1000).toLong().takeIf { at > 0.0 }
    }

    /**
     * @param rows the picker rows per agent profile (live + stored).
     * @param viewed per profile: conversation id → when the user last looked at it (epoch ms).
     * @param notes turns that ended while the app was running and may not be in [rows] yet.
     * @param viewing the conversation on screen right now (profile to id): whatever it says is seen, also when the clock of the phone is behind.
     */
    fun entries(
        rows: Map<String, List<SessionRow>>,
        viewed: Map<String, Map<String, Long>>,
        notes: Collection<DoneNote>,
        nowMs: Long,
        zone: ZoneId,
        viewing: Pair<String, String>? = null,
    ): DoneList {
        val start = startOfDay(nowMs, zone)
        val end = nextMidnight(nowMs, zone)
        val byKey = LinkedHashMap<String, DoneEntry>()
        fun isNew(profile: String, id: String, doneAt: Long) =
            viewing != profile to id && (viewed[profile]?.get(id)?.let { it < doneAt } ?: true)
        for (n in notes) {
            if (n.atMs < start || n.atMs >= end) continue
            byKey["${n.profile}:${n.sessionId}"] = DoneEntry(n.profile, n.sessionId, n.title, n.firstLine, n.atMs, isNew(n.profile, n.sessionId, n.atMs))
        }
        for ((profile, list) in rows) {
            for (row in list) {
                // A new turn started after the noted one: the old note no longer stands for the conversation.
                if (row.running && (row.lastActiveAt ?: 0.0) * 1000 > (byKey["$profile:${row.id}"]?.doneAtMs ?: Long.MAX_VALUE)) byKey.remove("$profile:${row.id}")
                val at = doneAtMs(row) ?: continue
                if (at < start || at >= end) continue
                val first = TurnTracker.firstLine(row.lastReply) ?: continue
                // The list row is the truth; a note only fills in until the row is there (and is newer than the row).
                val note = byKey["$profile:${row.id}"]
                if (note != null && note.doneAtMs > at) continue
                byKey["$profile:${row.id}"] = DoneEntry(profile, row.id, row.displayTitle.text(), first, at, isNew(profile, row.id, at))
            }
        }
        val sorted = byKey.values.sortedWith(compareByDescending<DoneEntry> { it.isNew }.thenByDescending { it.doneAtMs })
        return DoneList(sorted)
    }
}
