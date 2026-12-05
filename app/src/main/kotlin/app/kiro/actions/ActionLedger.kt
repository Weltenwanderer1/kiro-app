package app.kiro.actions

import android.content.SharedPreferences

/**
 * The persistent memory of action ids: an id that was received once is never handled a second time (a replay of the
 * stream, the same action sent twice), and one that was run or declined can not be run again by a second tap on an old
 * notification. Remembers the last [LIMIT] ids, also across a restart of the app.
 */
interface ActionLedger {
    /** True the first time [id] is seen; false for a repeat. */
    fun receive(id: String): Boolean

    /** True once per id: the one who gets it may execute (or decline). False when it was already settled. */
    fun settle(id: String): Boolean

    /** Sign-out: forget everything of the old account. */
    fun clear()

    companion object {
        const val LIMIT = 200
    }
}

class MemoryActionLedger : ActionLedger {
    private val seen = LinkedHashMap<String, Boolean>() // id -> settled

    @Synchronized override fun receive(id: String): Boolean {
        if (id in seen) return false
        seen[id] = false
        trim()
        return true
    }

    @Synchronized override fun settle(id: String): Boolean {
        if (seen[id] == true) return false
        seen[id] = true
        trim()
        return true
    }

    @Synchronized override fun clear() = seen.clear()

    private fun trim() {
        while (seen.size > ActionLedger.LIMIT) seen.remove(seen.keys.first())
    }
}

/**
 * [ActionLedger] in its own preferences file, one line per id (`<id> 0|1`). A new id is written with `commit()` (the
 * stream thread; it must survive a process kill, or the replay after the restart would run the action again), a
 * settled one with `apply()` (it may come from the main thread; in memory it counts at once).
 */
class PrefsActionLedger(private val prefs: SharedPreferences) : ActionLedger {
    private val seen = LinkedHashMap<String, Boolean>().also { map ->
        prefs.getString(KEY, "").orEmpty().lineSequence().forEach { line ->
            val i = line.lastIndexOf(' ')
            if (i > 0) map[line.substring(0, i)] = line.substring(i + 1) == "1"
        }
        while (map.size > ActionLedger.LIMIT) map.remove(map.keys.first())
    }

    @Synchronized override fun receive(id: String): Boolean {
        if (id in seen) return false
        seen[id] = false
        save(commit = true)
        return true
    }

    @Synchronized override fun settle(id: String): Boolean {
        if (seen[id] == true) return false
        seen[id] = true
        save(commit = false)
        return true
    }

    @Synchronized override fun clear() {
        seen.clear()
        prefs.edit().clear().apply()
    }

    private fun save(commit: Boolean) {
        while (seen.size > ActionLedger.LIMIT) seen.remove(seen.keys.first())
        // Ids never hold a space or a line break (the parser takes them as they are, so they are sanitised here).
        val text = seen.entries.joinToString("\n") { "${it.key.filter { c -> c != ' ' && c != '\n' && c != '\r' }} ${if (it.value) 1 else 0}" }
        val e = prefs.edit().putString(KEY, text)
        if (commit) e.commit() else e.apply()
    }

    private companion object {
        const val KEY = "ids"
    }
}
