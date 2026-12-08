package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
    /** Pinned rows stay visible whatever the filter says (0.9.5). */
    val visible: List<SessionRow> get() = if (showAutomatic) rows else rows.filter { !it.isAutomatic || it.pinned }
    val hasMore: Boolean get() = nextCursor != null
}

/**
 * The chat list of one contact: pinned first, then newest first, paged (the server's `next_cursor`), cron runs hidden unless asked
 * for, rename, pin and delete fenced by `session.mutate`. UI-free; tested with a fake [ChatBackend].
 *
 * 0.9.5: the gateway can stop listing a conversation that still exists (neither live nor stored, see [SeenSession]). The browser
 * remembers the rows it has seen ([seen], metadata only) and keeps one that went missing for [REMEMBER_MS] after it was last seen;
 * a pinned one is kept until the server says it is gone ([forget]) or it is deleted here.
 */
class SessionBrowser(
    private val profile: String,
    private val backend: ChatBackend,
    private val pageSize: Int = 30,
    /** Pages fetched at once at most while the filter keeps hiding rows (a page of 30 can be mostly cron runs). */
    private val maxPagesPerLoad: Int = 4,
    private val newRequestId: () -> String = { UUID.randomUUID().toString() },
    /** Where the seen rows live between app starts; null = remembered for this process only. */
    private val seen: SeenSessionStorage? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(SessionListState())
    val state: StateFlow<SessionListState> = _state.asStateFlow()
    private val lock = Mutex()

    /** What the server listed (live + stored pages so far), changed only by the server's answers and by own changes. */
    @Volatile private var listed: List<SessionRow> = emptyList()

    /** The rows seen so far, by id; read from [seen] on first use. Guarded by itself. */
    private val memory = HashMap<String, SeenSession>()
    private var memoryLoaded = false
    private val memoryLock = Mutex()

    /**
     * 0.9.6: when the user last looked at each conversation (epoch ms, by id), the „zuletzt angesehen“ of the bell. Time stamps only,
     * kept with the remembered rows; filled from the storage with the first load of the list or the first [markViewed].
     */
    private val _viewed = MutableStateFlow<Map<String, Long>>(emptyMap())
    val viewed: StateFlow<Map<String, Long>> = _viewed.asStateFlow()

    /**
     * Reloads from the top; the old list stays visible meanwhile. [quiet] (the bell's refresh): no spinner, and a failure says nothing
     * here (the list is the same as before; the bell just stays as it was).
     */
    suspend fun refresh(quiet: Boolean = false) = lock.withLock {
        if (!quiet) _state.update { it.copy(loading = true, error = null) }
        try {
            val (page, live) = coroutineScope {
                val liveAsync = async { liveOrEmpty() }
                backend.listSessionsPage(profile, pageSize, null) to liveAsync.await()
            }
            listed = sorted(merge(live, page.rows))
            remember(listed)
            _state.update { it.copy(rows = withMissing(page.nextCursor), nextCursor = page.nextCursor, loading = false, loaded = true) }
            fillUp()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(loading = false, error = if (quiet) it.error else describe(e, "Gespräche konnten nicht geladen werden")) }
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
        val have = listed.map { it.id }.toSet()
        listed = sorted(listed + page.rows.filter { it.id !in have })
        remember(page.rows)
        _state.update { it.copy(rows = withMissing(page.nextCursor), nextCursor = page.nextCursor) }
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
            change(row.id) { it.copy(title = clean) }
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

    /**
     * Deletes an own chat; Telegram and automatic runs are never deleted from here. The row also leaves the remembered rows.
     * "Not found" counts as deleted (a remembered row the server has dropped, or one deleted on another device).
     */
    suspend fun delete(row: SessionRow): Boolean {
        if (!row.isOwn) return false
        val failure = fenced(row.id, "delete", JsonObject(emptyMap()))
        if (failure != null && !(failure is RpcException && failure.isNotFound)) {
            _state.update { it.copy(error = describe(failure, "Löschen fehlgeschlagen")) }
            return false
        }
        forget(row.id)
        return true
    }

    /**
     * Pins or unpins any row (own, Telegram, automatic: the pin is only metadata). `session.mutate` op `sidebar`, `{pinned}`, with the
     * same fence as rename. A refusal leaves everything as it was and says why in [SessionListState.error].
     */
    suspend fun setPinned(row: SessionRow, pinned: Boolean): Boolean {
        val failure = fenced(row.id, "sidebar", buildJsonObject { put("pinned", pinned) })
        if (failure != null) {
            _state.update { it.copy(error = describe(failure, if (pinned) "Anpinnen fehlgeschlagen" else "Lösen fehlgeschlagen")) }
            return false
        }
        change(row.id) { it.copy(pinned = pinned) }
        return true
    }

    /**
     * The conversation is gone for good (the server answered "not found" on opening it, or it was deleted here): out of the list and
     * out of the remembered rows.
     */
    suspend fun forget(id: String) {
        listed = listed.filterNot { it.id == id }
        _state.update { s -> s.copy(rows = s.rows.filterNot { it.id == id }) }
        memoryLock.withLock {
            loadMemory()
            synchronized(memory) { memory.remove(id) }
            publishViewed()
            store()
        }
    }

    /** Applies [edit] to one row in the listed rows, the shown rows and the remembered rows, then keeps the order. */
    private suspend fun change(id: String, edit: (SessionRow) -> SessionRow) {
        listed = sorted(listed.map { if (it.id == id) edit(it) else it })
        var changed: SessionRow? = null
        _state.update { s ->
            s.copy(rows = sorted(s.rows.map { if (it.id == id) edit(it).also { r -> changed = r } else it }))
        }
        val row = changed ?: return
        if (row.isAutomatic && !row.pinned) return
        memoryLock.withLock {
            loadMemory()
            synchronized(memory) { memory[id] = SeenSession.of(row, memory[id]?.seenAtMs ?: clock(), memory[id]?.viewedAtMs) }
            store()
        }
    }

    /**
     * The session list changed elsewhere (`sessions.changed`): reload quietly unless a load is under way. Only a list somebody already
     * looked at, unless [force] (the bell needs every agent's rows, also those of a list that was never opened).
     */
    suspend fun changedElsewhere(force: Boolean = false) {
        if ((!_state.value.loaded && !force) || lock.isLocked) return
        refresh(quiet = force && !_state.value.loaded)
    }

    /**
     * The user looks at conversation [id] at [atMs] (default: now). Only moves forward. Written with the remembered rows
     * (time stamp only); a conversation the list does not know yet is kept as a view-only entry that never shows as a row.
     */
    suspend fun markViewed(id: String, atMs: Long = clock()) = memoryLock.withLock {
        loadMemory()
        val changed = synchronized(memory) {
            val cur = memory[id]
            if ((cur?.viewedAtMs ?: Long.MIN_VALUE) >= atMs) false
            else {
                memory[id] = cur?.copy(viewedAtMs = atMs) ?: SeenSession.viewedOnly(id, atMs)
                true
            }
        }
        if (changed) {
            publishViewed()
            store()
        }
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

    /** Pinned first, then the newest activity. */
    private fun sorted(rows: List<SessionRow>) = rows.sortedWith(compareByDescending<SessionRow> { it.pinned }.thenByDescending { it.sortKey })

    /**
     * [listed] plus the remembered rows the server did not list. A remembered row only counts as missing where the list reaches: with
     * more pages to load ([cursor]), a row older than the oldest loaded one is simply not loaded yet. A pinned one is always shown.
     */
    private fun withMissing(cursor: String?): List<SessionRow> {
        val have = listed.mapTo(HashSet()) { it.id }
        val oldest = listed.minOfOrNull { it.sortKey }
        val now = clock()
        val missing = synchronized(memory) {
            memory.values.filter { m ->
                !m.viewOnly && m.id !in have && (m.pinned || (
                    now - m.seenAtMs <= REMEMBER_MS && (cursor == null || oldest == null || (m.activeAt ?: 0.0) >= oldest)
                    ))
            }.map { it.toRow() }
        }
        return if (missing.isEmpty()) listed else sorted(listed + missing)
    }

    /** Fills [memory] from the storage once (off the main thread). Call under [memoryLock]. */
    private suspend fun loadMemory() {
        if (memoryLoaded) return
        val stored = seen?.let { s -> withContext(Dispatchers.IO) { runCatching { s.load(profile) }.getOrDefault(emptyList()) } }.orEmpty()
        synchronized(memory) { stored.forEach { memory.putIfAbsent(it.id, it) } }
        memoryLoaded = true
        publishViewed()
    }

    /** Hands the time stamps of [memory] to [viewed]. */
    private fun publishViewed() {
        val now = synchronized(memory) { memory.values.mapNotNull { m -> m.viewedAtMs?.let { m.id to it } }.toMap() }
        _viewed.value = now
    }

    /** Notes the rows the server just listed (metadata only) and writes them. Automatic runs are not remembered unless pinned. */
    private suspend fun remember(rows: List<SessionRow>) = memoryLock.withLock {
        loadMemory()
        val now = clock()
        synchronized(memory) { rows.filter { !it.isAutomatic || it.pinned }.forEach { memory[it.id] = SeenSession.of(it, now, memory[it.id]?.viewedAtMs) } }
        store()
    }

    /** Drops what is too old and writes the rest. Call under [memoryLock]. */
    private suspend fun store() {
        val now = clock()
        val snapshot = synchronized(memory) {
            memory.values.removeAll { !it.pinned && now - it.seenAtMs > REMEMBER_MS }
            // A cap so the file stays small: pinned rows first, then the most recently seen.
            if (memory.size > MAX_REMEMBERED) {
                val keep = memory.values.sortedWith(compareByDescending<SeenSession> { it.pinned }.thenByDescending { it.seenAtMs }).take(MAX_REMEMBERED).map { it.id }.toSet()
                memory.keys.retainAll(keep)
            }
            memory.values.toList()
        }
        seen?.let { s -> withContext(Dispatchers.IO) { runCatching { s.save(profile, snapshot) } } }
    }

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

        /** A conversation the gateway stopped listing stays this long after the app last saw it (not for pinned ones). */
        const val REMEMBER_MS = 14L * 24 * 60 * 60 * 1000
        const val MAX_REMEMBERED = 500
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
