package app.kiro.car

/** One line of a conversation as the notification shows it: Kiro's answer (or the app's notice) or what the user said. */
data class CarLine(val from: Who, val text: String, val time: Long) {
    enum class Who { USER, AGENT, APP }
}

/**
 * The unread lines of each contact's conversation, kept in memory for the notification (0.9.3). Android Auto shows only what
 * came in during the drive; the history of a chat is the app's job. Lines go when they are read (mark-as-read, the app comes to
 * the front, the notification is swiped away) and after [maxAgeMs]. In memory only: nothing of a conversation is written to disk.
 */
class ConversationLog(
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxLines: Int = 6,
    private val maxAgeMs: Long = 60 * 60_000L,
) {
    private val lines = mutableMapOf<String, MutableList<CarLine>>()

    @Synchronized
    fun add(profile: String, from: CarLine.Who, text: String, time: Long = clock()) {
        val list = lines.getOrPut(profile) { mutableListOf() }
        list += CarLine(from, text, time)
        while (list.size > maxLines) list.removeAt(0)
    }

    /** The current lines, oldest first; old ones are dropped on the way. */
    @Synchronized
    fun lines(profile: String): List<CarLine> {
        val list = lines[profile] ?: return emptyList()
        list.removeAll { clock() - it.time > maxAgeMs }
        return list.toList()
    }

    @Synchronized
    fun clear(profile: String) {
        lines.remove(profile)
    }

    @Synchronized
    fun clearAll() = lines.clear()
}
