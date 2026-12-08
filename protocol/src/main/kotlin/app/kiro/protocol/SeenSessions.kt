package app.kiro.protocol

/**
 * What the app remembers of a conversation it has seen in the list (0.9.5): only the metadata of a list row, never a message or a
 * preview. Used to keep a conversation in the list when the gateway stops listing it (loaded neither live nor stored, `ended_at` unset,
 * after an idle eviction) although it still exists and can be resumed by id.
 */
data class SeenSession(
    val id: String,
    val title: String,
    val source: String?,
    /** Last activity as the gateway reported it (epoch seconds); null when it had none. */
    val activeAt: Double?,
    val pinned: Boolean,
    /** When the app last saw this row in a feed (epoch ms); the 14 days are counted from here. */
    val seenAtMs: Long,
    /**
     * 0.9.6: when the user last looked at this conversation on this phone (epoch ms, only a time stamp), for the bell „Heute erledigt“.
     * Null = never. Kept across list refreshes.
     */
    val viewedAtMs: Long? = null,
    /** 0.9.6: only the viewed time stamp is known, the list never listed the row (a chat opened before the list loaded): never shown as a row. */
    val viewOnly: Boolean = false,
) {
    /** A list row without content; the list shows it like any other. */
    fun toRow() = SessionRow(
        id = id, title = title, source = source, startedAt = activeAt, lastActiveAt = activeAt,
        messageCount = 0, running = false, preview = null, lastReply = null, pinned = pinned,
    )

    companion object {
        fun of(row: SessionRow, seenAtMs: Long, viewedAtMs: Long? = null) = SeenSession(
            id = row.id, title = row.title, source = row.source, activeAt = row.sortKey.takeIf { it > 0.0 },
            pinned = row.pinned, seenAtMs = seenAtMs, viewedAtMs = viewedAtMs,
        )

        /** A conversation the list has not listed (yet) that was looked at at [viewedAtMs]. */
        fun viewedOnly(id: String, viewedAtMs: Long) = SeenSession(
            id = id, title = "", source = null, activeAt = null, pinned = false, seenAtMs = viewedAtMs, viewedAtMs = viewedAtMs, viewOnly = true,
        )
    }
}

/** Where the seen rows of one profile are kept between app starts. Implementations never throw; unreadable data loads as empty. */
interface SeenSessionStorage {
    fun load(profile: String): List<SeenSession>
    fun save(profile: String, rows: List<SeenSession>)
}
