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

    /** Renames an own chat. Returns false (with [SessionListState.error] set) when it did not work. */
    suspend fun rename(row: SessionRow, title: String): Boolean {
        val clean = title.trim().take(MAX_TITLE)
        if (!row.isOwn || clean.isEmpty()) return false
        val ok = fenced(row.id, "rename", buildJsonObject { put("title", clean) }, "Umbenennen fehlgeschlagen")
        if (ok) _state.update { s -> s.copy(rows = s.rows.map { if (it.id == row.id) it.copy(title = clean) else it }) }
        return ok
    }

    /** Deletes an own chat; Telegram and automatic runs are never deleted from here. */
    suspend fun delete(row: SessionRow): Boolean {
        if (!row.isOwn) return false
        val ok = fenced(row.id, "delete", JsonObject(emptyMap()), "Löschen fehlgeschlagen")
        if (ok) _state.update { s -> s.copy(rows = s.rows.filterNot { it.id == row.id }) }
        return ok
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
    private suspend fun fenced(id: String, operation: String, payload: JsonObject, failure: String): Boolean {
        var rev = 0L
        var gen = 0L
        for (attempt in 0..1) {
            try {
                backend.mutate(profile, id, operation, payload, rev, gen, newRequestId())
                return true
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
                _state.update { it.copy(error = describe(e, failure)) }
                return false
            } catch (e: Exception) {
                _state.update { it.copy(error = describe(e, failure)) }
                return false
            }
        }
        return false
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
        is RpcException -> e.message?.takeIf { it.isNotBlank() }?.let { "$fallback: $it" } ?: fallback
        else -> fallback
    }

    companion object {
        const val MIN_VISIBLE = 12
        const val LIVE_LIMIT = 50
        const val MAX_TITLE = 100 // the server refuses longer titles
    }
}
