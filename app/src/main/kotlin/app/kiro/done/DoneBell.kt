package app.kiro.done

import app.kiro.i18n.text
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.SessionRow
import app.kiro.push.TurnTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** „Fertig: <Titel>“ – the short hint when a turn ends while the user is in another conversation. */
data class DoneNotice(val profile: String, val sessionId: String, val title: String)

/**
 * The bell „Heute erledigt“ (0.9.6). Puts the picker rows of every agent ([rows]), the times the user last looked at a conversation
 * ([viewed], time stamps only) and the turns it saw ending ([turnFinished]) together into [list] with [DoneToday].
 *
 * Nothing runs in the background: the lists are loaded when the app opens or comes back ([refresh]), when the bell opens and when the
 * gateway says `sessions.changed` (the caller triggers [refresh] for those). Nothing but time stamps goes to the disk.
 */
class DoneBell(
    private val scope: CoroutineScope,
    private val profiles: List<String>,
    private val rows: (String) -> Flow<List<SessionRow>>,
    private val viewed: (String) -> Flow<Map<String, Long>>,
    private val markViewed: suspend (profile: String, id: String, atMs: Long) -> Unit,
    /** Loads the list of one agent again, quietly (a failure changes nothing). */
    private val reload: suspend (profile: String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    /** Wakes at midnight so the list empties although the app stays open. Off in tests. */
    midnightTicker: Boolean = true,
) {
    private val notes = MutableStateFlow<Map<String, DoneNote>>(emptyMap())
    private val viewing = MutableStateFlow<Pair<String, String>?>(null)
    private val tick = MutableStateFlow(0)

    @Volatile private var foreground = false
    @Volatile private var latestRows: Map<String, List<SessionRow>> = emptyMap()
    @Volatile private var latestViewed: Map<String, Map<String, Long>> = emptyMap()

    private val _notices = MutableSharedFlow<DoneNotice>(extraBufferCapacity = 4)
    val notices: SharedFlow<DoneNotice> = _notices.asSharedFlow()

    val list: StateFlow<DoneList> = run {
        val rowFlows = combine(profiles.map { p -> rows(p).map { p to it } }) { it.toMap() }
        val viewedFlows = combine(profiles.map { p -> viewed(p).map { p to it } }) { it.toMap() }
        combine(rowFlows, viewedFlows, notes, viewing, tick) { r, v, n, view, _ ->
            latestRows = r
            latestViewed = v
            DoneToday.entries(r, v, n.values, clock(), zone(), view)
        }.stateIn(scope, SharingStarted.Eagerly, DoneList())
    }

    /** The badge of the bell: conversations finished today that the user has not looked at since. */
    val unseen: StateFlow<Int> = list.map { it.unseen }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, 0)

    private val refreshing = AtomicBoolean(false)
    private val refreshAgain = AtomicBoolean(false)

    init {
        // What is on screen counts as seen, also when its answer is finished while the user watches (and the phone's clock is a bit behind).
        scope.launch {
            list.collect { l ->
                val v = viewing.value ?: return@collect
                val e = l.entries.firstOrNull { it.profile == v.first && it.sessionId == v.second } ?: return@collect
                if ((latestViewed[v.first]?.get(v.second) ?: 0L) < e.doneAtMs) runCatching { markViewed(v.first, v.second, maxOf(clock(), e.doneAtMs)) }
            }
        }
        if (midnightTicker) {
            scope.launch {
                while (isActive) {
                    val now = clock()
                    delay(DoneToday.nextMidnight(now, zone()) - now + 500)
                    tick.update { it + 1 }
                }
            }
        }
    }

    /** Loads every agent's list again (quietly, in parallel). A call during a load asks for one more round afterwards. */
    fun refresh() {
        if (!refreshing.compareAndSet(false, true)) {
            refreshAgain.set(true)
            return
        }
        scope.launch {
            try {
                do {
                    refreshAgain.set(false)
                    profiles.map { p -> async { runCatching { reload(p) } } }.awaitAll()
                    tick.update { it + 1 } // the day may have turned meanwhile
                } while (refreshAgain.get())
            } finally {
                refreshing.set(false)
            }
        }
    }

    /** The app is on screen (or not): the hint „Fertig: …“ comes only on screen. */
    fun setForeground(value: Boolean) {
        foreground = value
    }

    /**
     * The conversation the user is looking at right now (the chat is visible, nothing covers it), or null. It counts as seen at once and
     * stays seen while it is on screen.
     */
    fun viewing(profile: String?, sessionId: String?) {
        val now = if (profile != null && sessionId != null) profile to sessionId else null
        viewing.value = now
        if (now != null) scope.launch { runCatching { markViewed(now.first, now.second, clock()) } }
    }

    /** A card was tapped: the conversation counts as seen. */
    fun opened(entry: DoneEntry) {
        scope.launch { runCatching { markViewed(entry.profile, entry.sessionId, maxOf(clock(), entry.doneAtMs)) } }
    }

    /**
     * Kiro finished a turn while the app was running (also `TurnTracker.onDone` in the background). Seen live → seen; otherwise the
     * conversation is in the bell at once (and a short hint shows when the app is open in another conversation). The same turn twice is one.
     */
    fun turnFinished(profile: String, sessionId: String?, title: String?, text: String?) {
        if (sessionId == null) return
        val first = TurnTracker.firstLine(text) ?: return
        val now = clock()
        if (viewing.value == profile to sessionId) {
            scope.launch { runCatching { markViewed(profile, sessionId, now) } }
            return
        }
        val key = "$profile:$sessionId"
        val known = notes.value[key]
        if (known != null && now - known.atMs < SAME_TURN_MS) return
        val shownTitle = title?.takeIf { it.isNotBlank() }
            ?: latestRows[profile]?.firstOrNull { it.id == sessionId }?.displayTitle?.text()
            ?: Lang.s(R.string.home_menu_new_chat)
        notes.update { it + (key to DoneNote(profile, sessionId, shownTitle, first, now)) }
        if (foreground) _notices.tryEmit(DoneNotice(profile, sessionId, shownTitle))
    }

    /** Follows one agent's open chat: running → finished with a reply is the end of a turn. A chat read for reading only (Telegram) never counts. */
    fun watch(profile: String, states: Flow<ChatScreenState>) {
        scope.launch {
            var before: Snap? = null
            states.map { s ->
                val reply = if (s.chat.running) null else s.chat.items.lastOrNull { it is ChatItem.Assistant && it.text.isNotBlank() }?.let { (it as ChatItem.Assistant).text }
                Snap(s.sessionId, s.chat.running, reply, s.readOnly != null)
            }.distinctUntilChanged().collect { now ->
                val prev = before
                before = now
                if (prev != null && prev.running && !now.running && !now.readOnly && now.sessionId != null && prev.sessionId == now.sessionId) {
                    turnFinished(profile, now.sessionId, null, now.reply)
                }
            }
        }
    }

    private data class Snap(val sessionId: String?, val running: Boolean, val reply: String?, val readOnly: Boolean)

    private companion object {
        /** Two reports of one turn (the chat and the background tracker) within this time are one. */
        const val SAME_TURN_MS = 60_000L
    }
}
