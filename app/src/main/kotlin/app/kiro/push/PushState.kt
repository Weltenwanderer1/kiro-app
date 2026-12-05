package app.kiro.push

import android.content.SharedPreferences

/**
 * What the stream must remember across restarts: where to continue (`since=`) and which ids were already handled.
 * All calls come from the stream's IO coroutine, never from the main thread.
 */
interface PushState {
    /** The `since=` value for the next connection: the last handled message id, else the time of the first connection, else null. */
    fun cursor(): String?

    /** The first connection ever: remember the server time, so messages that arrive before the first push are not lost on a reconnect. */
    fun noteConnected(serverTimeSeconds: Long?)

    fun hasSeen(id: String): Boolean

    /** Marks [m] as handled and moves the cursor to it. */
    fun markSeen(m: NtfyMessage, nowMs: Long)

    /** When the last message was handled (device clock, ms), for the status line. */
    fun lastMessageAtMs(): Long?

    /** Sign-out: forget the cursor and the seen ids, so the next account starts fresh. */
    fun reset()
}

class MemoryPushState : PushState {
    private var lastId: String? = null
    private var firstTime: Long? = null
    private var lastAt: Long? = null
    private val seen = ArrayDeque<String>()

    override fun cursor(): String? = lastId ?: firstTime?.toString()
    override fun noteConnected(serverTimeSeconds: Long?) {
        if (lastId == null && firstTime == null && serverTimeSeconds != null) firstTime = serverTimeSeconds
    }

    override fun hasSeen(id: String) = id in seen
    override fun markSeen(m: NtfyMessage, nowMs: Long) {
        seen.addLast(m.id)
        while (seen.size > SEEN_LIMIT) seen.removeFirst()
        lastId = m.id
        lastAt = nowMs
    }

    override fun lastMessageAtMs() = lastAt

    override fun reset() {
        lastId = null
        firstTime = null
        lastAt = null
        seen.clear()
    }

    companion object {
        const val SEEN_LIMIT = 200
    }
}

/** [PushState] in its own preferences file. `commit()` on purpose: the stream runs on IO, and the cursor must survive a process kill. */
class PrefsPushState(private val prefs: SharedPreferences) : PushState {
    private val seen: ArrayDeque<String> = ArrayDeque(
        prefs.getString(KEY_SEEN, "").orEmpty().split('\n').filter { it.isNotBlank() }.takeLast(MemoryPushState.SEEN_LIMIT),
    )

    override fun cursor(): String? =
        prefs.getString(KEY_LAST_ID, null)?.takeIf { it.isNotBlank() }
            ?: prefs.getLong(KEY_FIRST_TIME, 0L).takeIf { it > 0 }?.toString()

    override fun noteConnected(serverTimeSeconds: Long?) {
        if (serverTimeSeconds == null || serverTimeSeconds <= 0) return
        if (cursor() != null) return
        prefs.edit().putLong(KEY_FIRST_TIME, serverTimeSeconds).commit()
    }

    override fun hasSeen(id: String) = id in seen

    override fun markSeen(m: NtfyMessage, nowMs: Long) {
        seen.addLast(m.id)
        while (seen.size > MemoryPushState.SEEN_LIMIT) seen.removeFirst()
        prefs.edit()
            .putString(KEY_LAST_ID, m.id)
            .putString(KEY_SEEN, seen.joinToString("\n"))
            .putLong(KEY_LAST_AT, nowMs)
            .commit()
    }

    override fun lastMessageAtMs(): Long? = prefs.getLong(KEY_LAST_AT, 0L).takeIf { it > 0 }

    override fun reset() {
        seen.clear()
        prefs.edit().clear().commit()
    }

    private companion object {
        const val KEY_LAST_ID = "last_id"
        const val KEY_FIRST_TIME = "first_time"
        const val KEY_LAST_AT = "last_at"
        const val KEY_SEEN = "seen"
    }
}
