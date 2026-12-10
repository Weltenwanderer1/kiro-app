package app.kiro.search

import app.kiro.i18n.text
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.protocol.ChatBackend
import app.kiro.protocol.SessionRow
import app.kiro.protocol.TranscriptRow
import app.kiro.push.InboxItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

enum class HitKind { SESSION_TITLE, SESSION_TEXT, INBOX }

/**
 * One line of the result list. [needle] is the beginning of the message that matched (for a hit inside a conversation): the chat
 * scrolls to the bubble that contains it.
 */
data class SearchHit(
    val kind: HitKind,
    /** Contact profile (Hermes profile) for a conversation hit; null for the inbox. */
    val profile: String?,
    val row: SessionRow?,
    val inboxId: String?,
    val title: String,
    /** Epoch seconds, for sorting and the date in the list. */
    val timeSec: Double,
    val snippet: Snippet,
    /** `user` / `assistant` / null (title, inbox). */
    val role: String? = null,
    val needle: String? = null,
)

/** How far the (background) loading of titles and contents is. [loaded]/[total]: conversations whose content is in. */
data class IndexProgress(
    val titlesLoaded: Boolean = false,
    val loaded: Int = 0,
    val total: Int = 0,
    /** Some contact or conversation could not be read (no connection, ...): the result may be incomplete. */
    val incomplete: Boolean = false,
    val version: Int = 0,
) {
    val finished: Boolean get() = titlesLoaded && loaded >= total
}

/**
 * What the search looks through, held in memory only (it dies with the session: signing out, restarting the app): the titles of
 * all conversations of every contact (`session.list`, paged) and the text of the newest [perContact] conversations of each
 * (`session.transcript`, loaded in the background, cancellable). Nothing is written to disk.
 */
class SearchIndex(
    private val backend: ChatBackend,
    private val profiles: List<String>,
    private val pageSize: Int = 50,
    private val maxPages: Int = 10,
    private val perContact: Int = PER_CONTACT,
    private val pagesPerSession: Int = 2,
    private val rowsPerPage: Int = 100,
    private val parallel: Int = 3,
    private val io: CoroutineDispatcher = Dispatchers.Default,
) {
    private class Entry(val profile: String, val row: SessionRow) {
        @Volatile var docs: List<MsgDoc>? = null
        val stamp: String get() = "${row.lastActiveAt}|${row.messageCount}"
        @Volatile var loadedStamp: String? = null
    }

    private class MsgDoc(val role: String, val text: String, val timeSec: Double?) {
        val doc = SearchText.Doc(text)
    }

    private val lock = Any()
    private var entries: Map<String, List<Entry>> = emptyMap()
    private val _progress = MutableStateFlow(IndexProgress())
    val progress: StateFlow<IndexProgress> = _progress.asStateFlow()

    /**
     * Loads titles and then contents. Safe to call again (when the screen opens): contents that have not changed are kept.
     * Cancelling the caller stops all requests. Failures never throw; they only mark the result as incomplete.
     */
    suspend fun load() {
        _progress.update { it.copy(titlesLoaded = false, loaded = 0, total = 0, incomplete = false, version = it.version + 1) }
        val fresh = LinkedHashMap<String, List<Entry>>()
        var incomplete = false
        for (p in profiles) {
            try {
                fresh[p] = listAll(p)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                incomplete = true
                fresh[p] = synchronized(lock) { entries[p].orEmpty() } // keep what we had
            }
        }
        // Keep the contents of conversations that did not change since the last load.
        val old = synchronized(lock) { entries.values.flatten().associateBy { it.row.id } }
        for (list in fresh.values) for (e in list) old[e.row.id]?.let { o -> if (o.loadedStamp == e.stamp) { e.docs = o.docs; e.loadedStamp = o.loadedStamp } }
        synchronized(lock) { entries = fresh }
        val wanted = fresh.values.flatMap { list -> list.filter { !it.row.isAutomatic }.sortedByDescending { it.row.sortKey }.take(perContact) }
        val todo = wanted.filter { it.docs == null }
        _progress.update { it.copy(titlesLoaded = true, loaded = wanted.size - todo.size, total = wanted.size, incomplete = incomplete, version = it.version + 1) }
        val gate = Semaphore(parallel)
        coroutineScope {
            for (e in todo) launch {
                gate.withPermit {
                    ensureActive()
                    try {
                        e.docs = readSession(e)
                        e.loadedStamp = e.stamp
                    } catch (c: CancellationException) {
                        throw c
                    } catch (x: Exception) {
                        _progress.update { it.copy(incomplete = true) }
                    }
                    _progress.update { it.copy(loaded = it.loaded + 1, version = it.version + 1) }
                }
            }
        }
    }

    private suspend fun listAll(profile: String): List<Entry> {
        val out = LinkedHashMap<String, Entry>()
        // Open conversations are not in the stored list yet; they come first so they win over a stored row with the same id.
        try {
            for (r in backend.listLiveSessions(profile, LIVE_LIMIT)) if (r.id.isNotBlank()) out.putIfAbsent(r.id, Entry(profile, r))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // old server or a failed call: the stored list still counts
        }
        var cursor: String? = null
        var pages = 0
        do {
            val page = backend.listSessionsPage(profile, pageSize, cursor)
            for (r in page.rows) if (r.id.isNotBlank()) out.putIfAbsent(r.id, Entry(profile, r))
            cursor = page.nextCursor
            pages++
        } while (cursor != null && pages < maxPages)
        return out.values.toList()
    }

    private suspend fun readSession(e: Entry): List<MsgDoc> {
        val docs = ArrayList<MsgDoc>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = backend.transcript(e.profile, e.row.id, rowsPerPage, cursor)
            for (r in page.rows) toDoc(r)?.let { docs += it }
            cursor = page.nextCursor
            pages++
        } while (cursor != null && pages < pagesPerSession)
        return docs
    }

    private fun toDoc(r: TranscriptRow): MsgDoc? {
        if (r.rowKind != "message" || (r.role != "user" && r.role != "assistant")) return null
        val t = r.text.trim()
        if (t.isEmpty() || t == "<private>") return null
        return MsgDoc(r.role, t, r.timestamp)
    }

    /** Everything that matches [query] right now, newest first, at most [limit] lines. */
    fun search(query: String, inbox: List<InboxItem>, limit: Int = MAX_HITS): List<SearchHit> {
        val tokens = SearchText.tokens(query)
        if (tokens.isEmpty() || tokens.sumOf { it.length } < MIN_QUERY) return emptyList()
        val hits = ArrayList<SearchHit>()
        for (m in inbox) {
            if (!SearchText.matches(m.title + "\n" + m.message, tokens)) continue
            // The line shows the body around the match; a match only in the title shows the title.
            val shown = if (m.message.isNotBlank() && SearchText.matches(m.message, tokens)) m.message else m.title.ifBlank { m.message }
            hits += SearchHit(
                HitKind.INBOX, null, null, m.id, m.title.ifBlank { Lang.s(R.string.search_hit_inbox) }, m.time.toDouble(),
                SearchText.snippet(shown, tokens),
            )
        }
        val snapshot = synchronized(lock) { entries }
        for ((profile, list) in snapshot) for (e in list) {
            val title = e.row.displayTitle.text()
            if (SearchText.matches(title, tokens)) {
                hits += SearchHit(HitKind.SESSION_TITLE, profile, e.row, null, title, e.row.sortKey, SearchText.snippet(title, tokens))
            }
            val docs = e.docs ?: continue
            var perSession = 0
            for (d in docs.asReversed()) {
                if (perSession >= PER_SESSION_HITS) break
                if (!SearchText.matches(d.doc, tokens)) continue
                perSession++
                hits += SearchHit(
                    HitKind.SESSION_TEXT, profile, e.row, null, title, d.timeSec ?: e.row.sortKey,
                    SearchText.snippet(d.text, tokens), role = d.role, needle = needleOf(d.text),
                )
            }
        }
        return hits.sortedByDescending { it.timeSec }.take(limit)
    }

    companion object {
        const val PER_CONTACT = 30
        const val LIVE_LIMIT = 50
        const val PER_SESSION_HITS = 3
        const val MAX_HITS = 120
        const val MIN_QUERY = 2

        /** The start of a message, enough to find its bubble again (the chat compares it folded). */
        fun needleOf(text: String): String = text.trim().replace(Regex("\\s+"), " ").take(60)
    }
}
