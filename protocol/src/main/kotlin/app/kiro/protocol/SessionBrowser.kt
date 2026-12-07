package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** One page of `session.list`; [nextCursor] is null on the last page. */
data class SessionPage(val rows: List<SessionRow>, val nextCursor: String?)

/** What a rename ended in. [Taken] carries the next free name ("Name #2", "#3" ...) for the dialog; nothing was changed then. */
sealed interface RenameResult {
    /** The server took the new title. */
    object Renamed : RenameResult

    /** Nothing asked of the server: not an own chat, or an empty title. */
    object Ignored : RenameResult

    /** Another conversation (any source, also one the list does not show) already has this name. */
    data class Taken(val suggestion: String) : RenameResult

    /** The change failed; [SessionListState.error] says why in German. */
    object Failed : RenameResult

    val ok: Boolean get() = this is Renamed
}

/** What the "Gespräche" list shows. [rows] is everything loaded, [visible] what survives the "automatische Läufe" switch. */
data class SessionListState(
    val rows: List<SessionRow> = emptyList(),
    val nextCursor: String? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val loaded: Boolean = false,
    val showAutomatic: Boolean = false,
    /** Short German text for a failed load or change (snackbar-like); null when fine. */
    val error: String? = null,
) {
    val visible: List<SessionRow> get() = if (showAutomatic) rows else rows.filterNot { it.isAutomatic }
    val hasMore: Boolean get() = nextCursor != null
}

/**
 * The chat list of one contact: newest first, paged (the server's `next_cursor`), cron runs hidden unless asked for,
 * rename and delete fenced by `session.mutate`. UI-free; tested with a fake [ChatBackend].
 */
class SessionBrowser(
    private val profile: String,
    private val backend: ChatBackend,
    private val pageSize: Int = 30,
    /** Pages fetched at once at most while the filter keeps hiding rows (a page of 30 can be mostly cron runs). */
    private val maxPagesPerLoad: Int = 4,
    private val newRequestId: () -> String = { UUID.randomUUID().toString() },
) {
    private val _state = MutableStateFlow(SessionListState())
    val state: StateFlow<SessionListState> = _state.asStateFlow()
    private val lock = Mutex()

    /** Reloads from the top; the old list stays visible meanwhile. */
    suspend fun refresh() = lock.withLock {
        _state.update { it.copy(loading = true, error = null) }
        try {
            val (page, live) = coroutineScope {
                val liveAsync = async { liveOrEmpty() }
                backend.listSessionsPage(profile, pageSize, null) to liveAsync.await()
            }
            _state.update { it.copy(rows = sorted(merge(live, page.rows)), nextCursor = page.nextCursor, loading = false, loaded = true) }
            fillUp()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(loading = false, error = describe(e, "Gespräche konnten nicht geladen werden")) }
        }
    }

    /** The next page, when the end of the list is reached. */
    suspend fun loadMore() = lock.withLock {
        val cursor = _state.value.nextCursor ?: return@withLock
        _state.update { it.copy(loadingMore = true, error = null) }
        try {
            appendPage(cursor)
            fillUp()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = describe(e, "Weitere Gespräche konnten nicht geladen werden")) }
        } finally {
            _state.update { it.copy(loadingMore = false) }
        }
    }

    /** Pages on while less than a screenful is visible (the filter hides cron runs) and the server has more. */
    private suspend fun fillUp() {
        var pages = 0
        while (pages++ < maxPagesPerLoad && _state.value.visible.size < MIN_VISIBLE) {
            val cursor = _state.value.nextCursor ?: return
            appendPage(cursor)
        }
    }

    private suspend fun appendPage(cursor: String) {
        val page = backend.listSessionsPage(profile, pageSize, cursor)
        _state.update { s ->
            val have = s.rows.map { it.id }.toSet()
            s.copy(rows = sorted(s.rows + page.rows.filter { it.id !in have }), nextCursor = page.nextCursor)
        }
    }

    fun setShowAutomatic(on: Boolean) = _state.update { it.copy(showAutomatic = on) }

    fun dismissError() = _state.update { it.copy(error = null) }

    /**
     * Renames an own chat. The gateway keeps every title unique across all conversations and answers a taken one with a bare
     * "internal error" (verified, fixture 24), so the title is looked up first ([isTaken]); the same lookup explains a failure
     * that still comes back (a race, or a holder the lookup could not see). Empty or blank titles are [RenameResult.Ignored].
     */
    suspend fun rename(row: SessionRow, title: String): RenameResult {
        val clean = normalizeTitle(title).take(MAX_TITLE)
        if (!row.isOwn || clean.isEmpty()) return RenameResult.Ignored
        // Keeping the own name is no conflict (the server allows it too).
        val keeps = clean == normalizeTitle(row.title)
        if (!keeps && isTaken(row, clean)) return RenameResult.Taken(suggestTitle(row, clean))
        val failure = fenced(row.id, "rename", buildJsonObject { put("title", clean) })
        if (failure == null) {
            _state.update { s -> s.copy(rows = s.rows.map { if (it.id == row.id) it.copy(title = clean) else it }) }
            return RenameResult.Renamed
        }
        if (failure is RpcException && !keeps && isTaken(row, clean)) return RenameResult.Taken(suggestTitle(row, clean))
        _state.update { it.copy(error = describeRename(failure)) }
        return RenameResult.Failed
    }

    /**
     * Whether another conversation already holds [title] (exactly, case-sensitive: the gateway's unique index compares the
     * stored text). Looks at everything the app knows, at the open conversation of that title, and at the stored sessions of every
     * source and the hidden ones (`session.list` query, a few pages). A lookup that fails counts as "not seen", the server decides then.
     */
    private suspend fun isTaken(row: SessionRow, title: String): Boolean = knownTitles(row, title).contains(title) || openHolder(row, title)

    /** The lowest free "Name #n": a trailing " #n" of the wish counts up from n+1, else from 2. */
    private suspend fun suggestTitle(row: SessionRow, wish: String): String {
        val m = Regex("^(.+) #(\\d+)$").find(wish)
        val base = m?.groupValues?.get(1) ?: wish
        var n = (m?.groupValues?.get(2)?.toIntOrNull()?.plus(1) ?: 2).coerceAtLeast(2)
        val taken = knownTitles(row, base)
        var candidate: String
        var tries = 0
        do {
            val suffix = " #$n"
            candidate = base.take(MAX_TITLE - suffix.length).trimEnd() + suffix
            n++
        } while (tries++ < MAX_SUGGESTIONS && (candidate in taken || openHolder(row, candidate)))
        return candidate
    }

    /** Normalised titles of every other conversation that contains [text] in its title, from the loaded list and the server's stored sessions. */
    private suspend fun knownTitles(row: SessionRow, text: String): Set<String> {
        val titles = HashSet<String>()
        _state.value.rows.forEach { if (it.id != row.id) titles += normalizeTitle(it.title) }
        var cursor: String? = null
        try {
            for (page in 0 until MAX_QUERY_PAGES) {
                val p = backend.searchSessionsPage(profile, text.take(MAX_QUERY), QUERY_PAGE, cursor)
                p.rows.forEach { if (it.id != row.id) titles += normalizeTitle(it.title) }
                cursor = p.nextCursor ?: break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // not seen: the server decides, and a failed rename is explained by a second look
        }
        return titles
    }

    /** An open conversation with exactly this title (the stored list does not have those yet). */
    private suspend fun openHolder(row: SessionRow, title: String): Boolean = try {
        backend.sessionByTitle(profile, title)?.let { it.id != row.id } ?: false
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /** Deletes an own chat; Telegram and automatic runs are never deleted from here. */
    suspend fun delete(row: SessionRow): Boolean {
        if (!row.isOwn) return false
        val failure = fenced(row.id, "delete", JsonObject(emptyMap()))
        if (failure != null) {
            _state.update { it.copy(error = describe(failure, "Löschen fehlgeschlagen")) }
            return false
        }
        _state.update { s -> s.copy(rows = s.rows.filterNot { it.id == row.id }) }
        return true
    }

    /** The session list changed elsewhere (`sessions.changed`): reload quietly unless a load is under way. */
    suspend fun changedElsewhere() {
        if (!_state.value.loaded || lock.isLocked) return
        refresh()
    }

    /**
     * `session.mutate` of a chat the app has not resumed: the fences are unknown, so start with zero; the gateway answers
     * `revision_conflict` with the real values (verified, fixture 21) and the call is repeated once with them.
     */
    private suspend fun fenced(id: String, operation: String, payload: JsonObject): Exception? {
        var rev = 0L
        var gen = 0L
        for (attempt in 0..1) {
            try {
                backend.mutate(profile, id, operation, payload, rev, gen, newRequestId())
                return null
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                val d = e.data as? JsonObject
                val fresh = d?.long("revision")
                if (e.reason?.contains("conflict") == true && fresh != null && attempt == 0) {
                    rev = fresh
                    gen = d.long("execution_generation") ?: 0
                    continue
                }
                return e
            } catch (e: Exception) {
                return e
            }
        }
        return IllegalStateException("fence retry exhausted")
    }

    /** Open sessions; the stored list does not have them until they are closed. Any failure (old server too) means none, quietly. */
    private suspend fun liveOrEmpty(): List<SessionRow> = try {
        backend.listLiveSessions(profile, LIVE_LIMIT)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    /** Live rows win over a stored row with the same id (they are newer); each id once. */
    private fun merge(live: List<SessionRow>, stored: List<SessionRow>): List<SessionRow> {
        val seen = HashSet<String>()
        return (live + stored).filter { seen.add(it.id) }
    }

    private fun sorted(rows: List<SessionRow>) = rows.sortedByDescending { it.sortKey }

    private fun describe(e: Exception, fallback: String) = when (e) {
        is NotConnectedException, is ConnectionLostException -> "Keine Verbindung – $fallback"
        // The gateway's catch-all text says nothing to a person.
        is RpcException -> e.message?.takeIf { it.isNotBlank() && !isInternalError(e) }?.let { "$fallback: $it" }
            ?: if (isInternalError(e)) "$fallback: Der Server meldet einen Fehler" else fallback
        else -> fallback
    }

    /** A failed rename that is no "taken" case: the catch-all answer most likely means the server refused the name. */
    private fun describeRename(e: Exception): String =
        if (e is RpcException && isInternalError(e)) "Umbenennen fehlgeschlagen: Der Server hat den Namen abgelehnt, vielleicht ist er schon vergeben"
        else describe(e, "Umbenennen fehlgeschlagen")

    private fun isInternalError(e: RpcException) = e.code == -32603 || e.message.equals("internal error", ignoreCase = true)

    companion object {
        const val MIN_VISIBLE = 12
        const val LIVE_LIMIT = 50
        const val MAX_TITLE = 100 // the server refuses longer titles
        private const val MAX_QUERY = 200 // `query` takes 1-200 characters
        private const val QUERY_PAGE = 200 // the most the gateway serves per page
        private const val MAX_QUERY_PAGES = 5
        private const val MAX_SUGGESTIONS = 200

        // The gateway's `sanitize_title`: control, zero-width and bidi characters go, whitespace runs become one space, ends are trimmed.
        private val CONTROL = Regex("[\\u0000-\\u0008\\u000b\\u000c\\u000e-\\u001f\\u007f]")
        private val INVISIBLE = Regex("[\\u200b-\\u200f\\u2028-\\u202e\\u2060-\\u2069\\ufeff\\ufffc\\ufff9-\\ufffb]")
        // Unicode whitespace like Python's `\s`, written so that both the JVM and Android's ICU regex engine accept it.
        // NEVER use the inline flag (?U) here: Android's ICU rejects it with a PatternSyntaxException, and because this is a
        // class initialiser that took the whole app down on every sign-in (0.8.2–0.9.2 start crash, 07.12.2026).
        private val SPACES = Regex("[\\s\\p{Z}\\u0085]+")

        /** A title the way the gateway stores it; two titles clash exactly when these are equal (case matters). */
        fun normalizeTitle(title: String): String = SPACES.replace(INVISIBLE.replace(CONTROL.replace(title, ""), ""), " ").trim()
    }
}
