package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.UUID

/** What the user attaches to a message; bytes are already read and size-checked by the UI layer. */
sealed interface OutgoingAttachment {
    val displayName: String

    /** Sent through `image.attach_bytes`; the model sees the picture. */
    data class Image(override val displayName: String, val base64: String) : OutgoingAttachment

    /** Sent through `file.attach`; the prompt gets the returned `@file:` reference. */
    data class File(override val displayName: String, val dataUrl: String) : OutgoingAttachment
}

/** Shown when the images of a message do not fit into memory (preparing, sending or sending again from the queue). */
val TOO_MANY_IMAGES: UiText = msg(MsgId.TOO_MANY_IMAGES)

data class ChatScreenState(
    val chat: ChatState = ChatState(),
    val sessionId: String? = null,
    val loading: Boolean = false,
    /** Short text for a transient problem (shown as a snackbar-like banner); null when fine. */
    val error: UiText? = null,
    val syncing: Boolean = false,
    val historyCursor: String? = null,
    val olderLoading: Boolean = false,
    /** Model/depth picks not yet confirmed by the gateway: queued behind a running turn, or waiting for the first message. */
    val pending: ModelSelection? = null,
    /** A `session.mutate` is in flight. */
    val modelBusy: Boolean = false,
    /** Short text for a failed model change (snackbar); null when fine. */
    val modelNotice: UiText? = null,
    /** A chat of another surface shown for reading only (Telegram): not resumed, nothing can be written to it. */
    val readOnly: ReadOnlyChat? = null,
) {
    /** What the chip shows: the confirmed values with unconfirmed picks laid over them. */
    val shownSelection: ModelSelection
        get() {
            val p = pending ?: return chat.selection
            val s = chat.selection
            return ModelSelection(
                model = p.model ?: s.model,
                provider = if (p.model != null) p.provider else s.provider,
                effort = p.effort ?: s.effort,
            )
        }
}

/** A chat opened for reading: [sourceId] is the stored session, [origin] says where it lives ("Telegram"). */
data class ReadOnlyChat(val sourceId: String, val title: UiText, val origin: UiText) {
    /** First line of a new app chat that carries on from this one. */
    val reference: UiText get() = msg(MsgId.READONLY_REFERENCE, origin, title)
}

/** The model catalogue of the controller's profile, loaded on demand and kept for the process. */
data class CatalogState(val catalog: ModelCatalog? = null, val loading: Boolean = false, val error: UiText? = null)

/**
 * The logic of one open conversation with one contact (Hermes profile): open/resume, live events, send with
 * attachments, interrupt/steer, answer clarify/approval, and heal after a reconnect. UI-free so it is tested on
 * the JVM with a fake [ChatBackend].
 *
 * The session id is created lazily on the first message so "new chat" does not litter the list with empty sessions.
 */
class ChatController(
    val profile: String,
    private val backend: ChatBackend,
    private val scope: CoroutineScope,
    private val events: Flow<IncomingFrame.Event>,
    private val connection: StateFlow<ConnectionState>,
    /** Offline queue (0.5); without it a message that cannot be sent shows the red "Erneut senden" bubble as before. */
    private val outbox: Outbox? = null,
    private val outboxFiles: OutboxFiles? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The queue sent [n] messages (one pass); the app shows "N Nachrichten gesendet" when it was in the background. */
    private val onQueueSent: (n: Int) -> Unit = {},
    /** 0.9.4: scheduled messages ("Senden planen"); only asked whether this chat still has one (an empty session is not thrown away then). */
    private val scheduled: ScheduledStore? = null,
    /** 0.9.4: a queued message went out (also one that was scheduled): the app records it and says so when nobody is looking. */
    private val onDelivered: (QueuedMessage) -> Unit = {},
    /** 0.9.5: opening a conversation was answered with "not found" (it is gone): the list forgets it. Called with the session id, quickly and without blocking. */
    private val onNotFound: (sessionId: String) -> Unit = {},
    /** 0.12: the longest a message may stay on "Wird gesendet …" (uploads and the answer to `prompt.submit` together); then it shows as not sent, with retry. */
    private val sendDeadlineMs: Long = 300_000,
    /** 0.13: narrows the server's catalogue (every authenticated provider) to the providers this server offers in the chat. */
    private val offer: (ModelCatalog) -> ModelCatalog = { it },
    /** 0.13: a turn of this chat ended with [ModelSelection] as the server confirmed it (the quick picker's "recent" list). */
    private val onTurnDone: (ModelSelection) -> Unit = {},
    /** 0.14.3: the message text when only files are sent (the app gives it in its own language). */
    private val attachmentOnlyText: () -> String = { "See attachment." },
    private val newRequestId: () -> String = { UUID.randomUUID().toString() },
    // Stays last: tests pass it as a trailing lambda.
    private val newSubmissionId: () -> String = { UUID.randomUUID().toString() },
) {
    private val _state = MutableStateFlow(ChatScreenState())
    val state: StateFlow<ChatScreenState> = _state.asStateFlow()

    /** The queued messages of the conversation that is open (in the order they will go out); empty for a chat shown for reading. */
    val queued: StateFlow<List<QueuedMessage>> =
        if (outbox == null) MutableStateFlow(emptyList())
        else kotlinx.coroutines.flow.combine(
            outbox.items,
            _state.map { s -> if (s.readOnly != null) null else conversationKey(s.sessionId) }.distinctUntilChanged(),
        ) { items, key -> if (key == null) emptyList() else items.filter { it.profile == profile && it.conversation == key } }
            .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())

    private var drain: OutboxDrain? = null

    private val _catalog = MutableStateFlow(CatalogState())

    /** The catalogue as the chat offers it (narrowed by [offer]). */
    val catalog: StateFlow<CatalogState> = _catalog.asStateFlow()

    /** The catalogue as the server sent it, kept so a changed "Offer in chat" applies without a new request. */
    @Volatile private var rawCatalog: ModelCatalog? = null
    private val catalogLock = Mutex()
    private val slashLock = Mutex()
    private val _slash = MutableStateFlow(SlashCatalogState())

    /** The "/" commands of this profile: loaded on demand, kept for the process. */
    val slash: StateFlow<SlashCatalogState> = _slash.asStateFlow()
    private val pickLock = Mutex()
    private var pendingJob: Job? = null

    private val mutex = Mutex()
    private var subscriptionId: String? = null
    private var eventsJob: Job? = null
    private var connectionJob: Job? = null
    private var lastSeenLink = -1

    /** Opening failed (no connection yet): the next connect must load instead of replay. */
    @Volatile private var needsLoad = false

    /** Sends that failed and can be retried: local item id -> (text, attachments, submissionId). */
    private data class Retry(val text: String, val attachments: List<OutgoingAttachment>, val submissionId: String, val voice: VoiceTurn?, val queued: Boolean = false)

    private val retryable = mutableMapOf<String, Retry>()

    /** 0.12: local bubbles whose delivery is running right now; a "Wird gesendet …" bubble that is not in here has nobody who would ever settle it. */
    private val inFlight: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 0.12: local bubbles the server has shown to have the message (the reloaded history holds it, by submission id or text) before the answer to `prompt.submit` came. A turn that started is NOT proof. */
    private val arrived: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 0.12: local bubbles whose `prompt.submit` has been called (set right before the call): only these can be the cause of a turn that starts. */
    private val submitted: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    val sessionId: String? get() = _state.value.sessionId

    /** Starts watching events and reconnects. Call once. */
    fun attach() {
        if (connectionJob != null) return
        drain = outbox?.let { ob ->
            OutboxDrain(
                profile = profile, outbox = ob, scope = scope, connected = { connection.value is ConnectionState.Connected },
                clock = clock, deliver = { m -> deliverQueued(m) }, onSent = onQueueSent,
            ).also { it.start() }
        }
        connectionJob = scope.launch {
            connection.collect { c ->
                if (c is ConnectionState.Connected) {
                    val first = lastSeenLink < 0
                    val reconnected = !first && c.link != lastSeenLink
                    lastSeenLink = c.link
                    if (reconnected || needsLoad) resync()
                    // Only after the chat is loaded again, so a queued message lands in the chat the user sees.
                    drain?.kick(reset = true)
                }
            }
        }
        // A pick made while a turn was running is applied as soon as the turn is over.
        pendingJob = scope.launch {
            _state.map { it.chat.running }.distinctUntilChanged().collect { running ->
                if (!running && _state.value.pending != null) flushPicks()
            }
        }
    }

    fun detachController() {
        drain?.stop(); drain = null
        pendingJob?.cancel(); pendingJob = null
        connectionJob?.cancel(); connectionJob = null
        eventsJob?.cancel(); eventsJob = null
    }

    /** Opens an existing session ([sessionId]) or an empty draft (null). */
    suspend fun open(sessionId: String?) = mutex.withLock {
        closeCurrent()
        _state.value = ChatScreenState(sessionId = sessionId, loading = sessionId != null)
        if (sessionId == null) return@withLock
        try {
            loadSession(sessionId, rebuild = true)
            startEvents(sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            needsLoad = true
            startEvents(sessionId)
            if (e is RpcException && e.isNotFound) runCatching { onNotFound(sessionId) }
            _state.update { it.copy(loading = false, error = describe(e, msg(MsgId.LOAD_CHAT_FAILED))) }
        }
    }

    private suspend fun closeCurrent() {
        eventsJob?.cancel()
        retryable.clear()
        subscriptionId?.let { sub -> this.sessionId?.let { s -> runCatching { backend.detach(s, sub) } } }
        subscriptionId = null
        needsLoad = false
    }

    /**
     * Shows a chat of another surface for reading: only `session.transcript`, never `session.resume`, because resuming
     * a Telegram chat mounts it on the Telegram lane and the next reply would go out there (probe, SPEC-0.3.1 B5).
     */
    suspend fun openReadOnly(row: SessionRow) = mutex.withLock {
        closeCurrent()
        val info = ReadOnlyChat(row.id, row.displayTitle, row.originLabel)
        _state.value = ChatScreenState(sessionId = null, loading = true, readOnly = info)
        try {
            val page = backend.transcript(profile, row.id)
            _state.update { s -> s.copy(chat = ChatState(items = ChatReducer.fromTranscript(page.rows)), loading = false, historyCursor = page.nextCursor) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is RpcException && e.isNotFound) runCatching { onNotFound(row.id) }
            _state.update { it.copy(loading = false, error = describe(e, msg(MsgId.LOAD_CHAT_FAILED))) }
        }
    }

    /** "Hier weitermachen": a fresh app chat; returns the reference line for its first message. */
    suspend fun continueFromReadOnly(): UiText? {
        val ref = _state.value.readOnly?.reference ?: return null
        open(null)
        return ref
    }

    private fun startEvents(sessionId: String) {
        eventsJob?.cancel()
        // UNDISPATCHED: subscribe before this returns, so the first events of a turn started right after are not lost.
        eventsJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            events.filter { it.sessionId == sessionId }.collect { ev ->
                var fresh = false
                _state.update { s ->
                    val next = ChatReducer.reduce(s.chat, ev)
                    fresh = ev.seq == null || next.lastSeq == ev.seq && s.chat.lastSeq != ev.seq
                    // A turn that starts on an idle chat is proof that the prompt arrived, whatever happened to its answer.
                    s.copy(chat = if (ev.type == "message.start" && !s.chat.running) settleOnTurnStart(next) else next)
                }
                // 0.13: a turn that ran (not one that failed, not a replayed duplicate) counts for the model it ran with.
                if (ev.type == "message.complete" && fresh && !failedTurn(ev)) {
                    runCatching { onTurnDone(_state.value.chat.selection) }
                }
            }
        }
    }

    /** Resume + (history | replay). [rebuild] reloads the whole transcript instead of replaying events. */
    private suspend fun loadSession(sessionId: String, rebuild: Boolean) {
        val snap = backend.resumeSession(profile, sessionId)
        subscriptionId = snap.subscriptionId
        var replayed: ReplayResult? = null
        val cur = _state.value.chat
        if (!rebuild && cur.lastSeq > 0 && cur.replayEpoch != null && cur.replayEpoch == snap.replayEpoch) {
            replayed = runCatching { backend.eventsSince(profile, sessionId, cur.lastSeq, cur.replayEpoch) }.getOrNull()
        }
        if (replayed != null && !replayed.snapshotRequired && !replayed.truncated) {
            _state.update { s ->
                val folded = ChatReducer.reduceAll(s.chat, replayed.events.filter { it.sessionId.isBlank() || it.sessionId == sessionId })
                s.copy(chat = settleStale(ChatReducer.applySnapshot(folded, snap)), loading = false, syncing = false)
            }
        } else {
            val page = backend.transcript(profile, sessionId)
            _state.update { s ->
                val history = ChatReducer.fromTranscript(page.rows)
                val queued = snap.pending.filter { it.status == "queued" && it.text.isNotBlank() }
                    .map { ChatItem.User("q:${it.admissionId}", it.text, sendState = SendState.QUEUED) }
                // Local sends that never made it (or are still in flight) stay visible after the rebuild, unless the
                // server copy is in the history now: then that one stands and the local bubble goes (no double, no stuck "Wird gesendet").
                val localOpen = withoutArrived(s.chat.items, history + queued)
                val base = ChatState(
                    items = history + queued + localOpen,
                    running = snap.running,
                    executionGeneration = snap.executionGeneration,
                    lastSeq = snap.lastSequence,
                    replayEpoch = snap.replayEpoch,
                    usage = s.chat.usage,
                )
                s.copy(chat = ChatReducer.applySnapshot(base, snap), loading = false, syncing = false, historyCursor = page.nextCursor)
            }
        }
    }

    /**
     * The local bubbles of [prior] that are still open (not sent / in flight / system lines) after the server's own rows
     * ([server]) were loaded. A local user bubble that has a server copy beyond the ones already accounted for is dropped
     * (its delivery is then known to have arrived); the same holds for a failed one. Matching is by text, in order, so
     * the same sentence sent twice stays two bubbles.
     */
    private fun withoutArrived(prior: List<ChatItem>, server: List<ChatItem>): List<ChatItem> {
        val serverUsers = server.filterIsInstance<ChatItem.User>()
        // A server row that carries the submission id is matched by it (exact); only rows without one are matched by text.
        val storedIds = serverUsers.mapNotNull { it.submissionId }.toSet()
        val free = serverUsers.filter { it.submissionId == null }.toMutableList()
        fun take(local: ChatItem.User): Boolean {
            val t = local.text.trim()
            val i = free.indexOfFirst { val st = it.text.trim(); st == t || st.startsWith(t + "\n") }
            if (i < 0) return false
            free.removeAt(i)
            return true
        }
        fun stored(local: ChatItem.User) = local.id.startsWith("l:") && local.id.removePrefix("l:") in storedIds
        // What was already delivered and shown before takes its server copy first.
        prior.filterIsInstance<ChatItem.User>().filter { (it.sendState == SendState.SENT || it.sendState == SendState.QUEUED) && !stored(it) }.forEach { take(it) }
        return prior.mapNotNull { item ->
            when {
                item is ChatItem.System -> item
                item is ChatItem.User && (item.sendState == SendState.SENDING || item.sendState == SendState.FAILED) ->
                    if (stored(item) || take(item)) {
                        arrived += item.id
                        retryable.remove(item.id)
                        null
                    } else if (item.sendState == SendState.SENDING && item.id !in inFlight) {
                        notSent(item) // nobody is delivering it any more
                    } else item
                else -> null
            }
        }
    }

    /** A message on "Wird gesendet …" that nobody delivers any more must not stay that way. */
    private fun settleStale(c: ChatState): ChatState =
        if (c.items.none { it is ChatItem.User && it.sendState == SendState.SENDING && it.id !in inFlight }) c
        else c.copy(items = c.items.map { if (it is ChatItem.User && it.sendState == SendState.SENDING && it.id !in inFlight) notSent(it) else it })

    private fun notSent(u: ChatItem.User) = u.copy(sendState = SendState.FAILED, error = msg(MsgId.SEND_FAILED))

    /**
     * The turn began on an idle chat: the oldest message that is on "Wird gesendet …" AND whose `prompt.submit` has been called is
     * the likeliest cause, so it shows "sent" (provisional: this is a guess, not proof, see [arrived]; the answer or the failure of
     * its own submit still decides). A message whose upload is still running cannot have started a turn.
     */
    private fun settleOnTurnStart(c: ChatState): ChatState {
        val i = c.items.indexOfFirst { it is ChatItem.User && it.id.startsWith("l:") && it.sendState == SendState.SENDING && it.id in submitted }
        if (i < 0) return c
        val u = c.items[i] as ChatItem.User
        return c.copy(items = c.items.toMutableList().also { it[i] = u.copy(sendState = SendState.SENT, error = null) })
    }

    /** After a reconnect: new socket, new subscription; catch up on what streamed while we were away. */
    private suspend fun resync() {
        val sid = sessionId ?: return
        mutex.withLock {
            _state.update { it.copy(syncing = true) }
            try {
                loadSession(sid, rebuild = needsLoad)
                needsLoad = false
                _state.update { it.copy(error = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(syncing = false, error = describe(e, msg(MsgId.SYNC_FAILED))) }
            }
        }
    }

    private fun failedTurn(ev: IncomingFrame.Event): Boolean {
        val status = ev.payload.str("status")
        val outcome = ev.payload.str("outcome")
        return status == "error" || outcome == "failed" || outcome == "error"
    }

    /** Pull-to-refresh / "Neu laden". */
    suspend fun reload() = mutex.withLock {
        _state.value.readOnly?.let { ro ->
            try {
                val page = backend.transcript(profile, ro.sourceId)
                _state.update { s -> s.copy(chat = ChatState(items = ChatReducer.fromTranscript(page.rows)), historyCursor = page.nextCursor, error = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = describe(e, msg(MsgId.RELOAD_FAILED))) }
            }
            return@withLock
        }
        val sid = sessionId ?: return@withLock
        try {
            loadSession(sid, rebuild = true)
            _state.update { it.copy(error = null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = describe(e, msg(MsgId.RELOAD_FAILED))) }
        }
    }

    suspend fun loadOlder() {
        val cursor = _state.value.historyCursor ?: return
        val sid = _state.value.readOnly?.sourceId ?: sessionId ?: return
        if (_state.value.olderLoading) return
        _state.update { it.copy(olderLoading = true) }
        try {
            val page = backend.transcript(profile, sid, cursor = cursor)
            val older = ChatReducer.fromTranscript(page.rows)
            _state.update { s ->
                val have = s.chat.items.map { it.id }.toSet()
                s.copy(
                    chat = s.chat.copy(items = older.filter { it.id !in have } + s.chat.items),
                    historyCursor = page.nextCursor,
                    olderLoading = false,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(olderLoading = false, error = describe(e, msg(MsgId.LOAD_OLDER_FAILED))) }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    // ---- sending -------------------------------------------------------------------------------------------------------

    /**
     * Sends a message. While a turn runs the gateway queues it (verified: `status:"queued"`), so this is also the
     * "send during streaming" path. Returns when the gateway accepted (or refused) the prompt: true = accepted, false =
     * not sent (the bubble shows the error and a retry). [voice] marks a spoken turn (`voice_turn`, optional `interrupted`).
     */
    suspend fun send(text: String, attachments: List<OutgoingAttachment> = emptyList(), voice: VoiceTurn? = null, shownAs: String? = null, queued: Boolean = false): Boolean =
        // 0.12: the delivery belongs to the controller, not to whoever asked: leaving the screen (or a recreated activity) cancels
        // the caller, never the message on its way. The caller still gets the answer while it waits.
        scope.async { sendNow(text, attachments, voice, shownAs, queued) }.await()

    private suspend fun sendNow(text: String, attachments: List<OutgoingAttachment>, voice: VoiceTurn?, shownAs: String?, queued: Boolean): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() && attachments.isEmpty()) return false
        if (_state.value.readOnly != null) return false
        val submissionId = newSubmissionId()
        // Offline, or behind messages that still wait: into the queue (spoken turns and commands that start a turn never wait).
        if (outbox != null && voice == null && shownAs == null && mustQueue()) {
            if (enqueue(submissionId, clean, attachments)) return true
        }
        val localId = "l:$submissionId"
        inFlight += localId
        _state.update { s ->
            s.copy(
                chat = s.chat.copy(
                    // [shownAs]: a command that starts a turn shows what the user typed, not the prompt the gateway built from it.
                    items = s.chat.items + ChatItem.User(localId, shownAs?.takeIf { it.isNotBlank() } ?: clean, attachments.map { it.displayName }, SendState.SENDING),
                ),
                error = null,
            )
        }
        return deliver(localId, clean, attachments, submissionId, voice, queued)
    }

    suspend fun retry(localId: String) {
        val r = retryable[localId] ?: return
        inFlight += localId
        setUserState(localId, SendState.SENDING, null)
        scope.async { deliver(localId, r.text, r.attachments, r.submissionId, r.voice, r.queued) }.await()
    }

    private suspend fun deliver(localId: String, text: String, attachments: List<OutgoingAttachment>, submissionId: String, voice: VoiceTurn?, queued: Boolean = false): Boolean {
        retryable[localId] = Retry(text, attachments, submissionId, voice, queued)
        inFlight += localId
        try {
            val adm = withTimeout(sendDeadlineMs) {
                val sid = ensureSession()
                // A model/depth picked before the first message of a new chat goes in before the prompt does.
                if (_state.value.pending != null) flushPicks()
                submitTo(sid, text, attachments, submissionId, voice, queued) { submitted += localId }
            }
            retryable.remove(localId)
            setUserState(localId, if (adm.queued && _state.value.chat.running) SendState.QUEUED else SendState.SENT, null)
            return true
        } catch (e: TimeoutCancellationException) {
            // The answer did not come in time: like a lost connection (the message may have arrived; the id makes a repeat harmless).
            return undelivered(localId, text, attachments, submissionId, voice, e, connectionProblem = true)
        } catch (e: CancellationException) {
            throw e // the finally below leaves "nicht gesendet" + retry instead of "Wird gesendet …"
        } catch (e: Exception) {
            return undelivered(localId, text, attachments, submissionId, voice, e, connectionProblem = e.isConnectionProblem())
        } catch (e: OutOfMemoryError) {
            // An Error, not an Exception: the bubble turns red (with retry) instead of the app dying.
            setUserState(localId, SendState.FAILED, TOO_MANY_IMAGES)
            return false
        } finally {
            inFlight -= localId
            arrived -= localId
            submitted -= localId
            // Whatever ended this delivery, the bubble must not stay on "Wird gesendet …".
            _state.update { s ->
                if (s.chat.items.none { it.id == localId && it is ChatItem.User && it.sendState == SendState.SENDING }) s
                else s.copy(chat = s.chat.copy(items = s.chat.items.map { if (it.id == localId && it is ChatItem.User) notSent(it) else it }))
            }
        }
    }

    private suspend fun undelivered(localId: String, text: String, attachments: List<OutgoingAttachment>, submissionId: String, voice: VoiceTurn?, e: Exception, connectionProblem: Boolean): Boolean {
        // Only proof counts: the stored history holds the message (by submission id or text) while the answer was on its way. A bubble
        // that merely turned "sent" because some turn started is not proof: the upload or the submit may still have been lost.
        if (localId in arrived) {
            retryable.remove(localId)
            return true
        }
        // The connection broke on the way: the message is kept in the queue (same submission id, so the gateway
        // recognises it if it had arrived after all) instead of ending as a red bubble.
        if (outbox != null && voice == null && connectionProblem && enqueue(submissionId, text, attachments)) {
            retryable.remove(localId)
            _state.update { s -> s.copy(chat = s.chat.copy(items = s.chat.items.filterNot { it.id == localId })) }
            return true
        }
        setUserState(localId, SendState.FAILED, describe(e, msg(MsgId.SEND_FAILED)))
        return false
    }

    /** Uploads the attachments and submits the prompt; the one place where a message goes to the gateway. */
    private suspend fun submitTo(
        sid: String, text: String, attachments: List<OutgoingAttachment>, submissionId: String, voice: VoiceTurn?, queued: Boolean = false,
        beforeSubmit: () -> Unit = {},
    ): Admission = submitTo(sid, text, attachments.size, { attachments[it] }, submissionId, voice, queued, beforeSubmit)

    /**
     * Same, with the attachments fetched one at a time by [attachmentAt]: a queued message reads its (encrypted) file, uploads
     * it and lets go of it before the next one, so its images are never all in memory together.
     */
    private suspend fun submitTo(sid: String, text: String, count: Int, attachmentAt: suspend (Int) -> OutgoingAttachment, submissionId: String, voice: VoiceTurn?, queued: Boolean = false, beforeSubmit: () -> Unit = {}): Admission {
        val images = mutableListOf<StagedImage>()
        val refs = mutableListOf<String>()
        for (i in 0 until count) {
            when (val a = attachmentAt(i)) {
                is OutgoingAttachment.Image -> images += backend.attachImage(profile, sid, a.base64, a.displayName)
                is OutgoingAttachment.File -> refs += backend.attachFile(profile, sid, a.dataUrl, a.displayName).refText
            }
        }
        val body = listOf(text).plus(refs).filter { it.isNotBlank() }.joinToString("\n")
            .ifBlank { attachmentOnlyText() }
        beforeSubmit() // from here the prompt may reach the server: a turn that starts can be this message's
        return backend.submit(profile, sid, body, submissionId, images, voice, queued)
    }

    // ---- offline queue --------------------------------------------------------------------------------------------------

    private fun currentConversation() = conversationKey(sessionId)

    /** No connection, or earlier messages of this chat still wait (nothing may overtake them). */
    private fun mustQueue(): Boolean {
        val ob = outbox ?: return false
        return connection.value !is ConnectionState.Connected || ob.items.value.any { it.profile == profile && it.conversation == currentConversation() }
    }

    private fun Exception.isConnectionProblem() =
        this is NotConnectedException || this is ConnectionLostException || this is ServerUnreachableException || this is AuthException

    /**
     * Puts the message into the queue (files first, so nothing is queued that could not be sent later). False when the files
     * could not be stored: the caller then shows the message as not sent, as before the queue existed.
     */
    private suspend fun enqueue(submissionId: String, text: String, attachments: List<OutgoingAttachment>): Boolean {
        val ob = outbox ?: return false
        val stored = try {
            if (attachments.isEmpty()) emptyList() else (outboxFiles ?: return false).stash(submissionId, attachments)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { outboxFiles?.delete(submissionId) }
            return false
        } catch (e: OutOfMemoryError) {
            runCatching { outboxFiles?.delete(submissionId) }
            return false // the message then shows as not sent (retry), instead of the app dying
        }
        ob.add(QueuedMessage(submissionId, profile, sessionId, text, stored, clock()))
        _state.update { it.copy(error = null) }
        drain?.kick()
        return true
    }

    /** Tries the queue now (a scheduled message just became due, or the app was started by its alarm). */
    fun kickOutbox() { drain?.kick(reset = true) }

    /**
     * The conversation a message planned now belongs to: the open session, or - for a new chat that has no session yet - one created
     * right away, so "in diesem Gespräch" stays true. Null when that is not possible now (no connection): the message then goes into
     * a new chat when its time comes.
     */
    suspend fun scheduleTarget(): String? {
        sessionId?.let { return it }
        if (connection.value !is ConnectionState.Connected) return null
        return try { ensureSession() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
    }

    /** "Jetzt senden" (or "Senden" on a message that was too old): tries again at once, in order. */
    fun sendQueuedNow(id: String) {
        val ob = outbox ?: return
        ob.update(id) { if (it.status == QueueStatus.ASK) it.copy(status = QueueStatus.FORCED, error = null) else it.copy(error = null) }
        if (connection.value !is ConnectionState.Connected) {
            _state.update { it.copy(modelNotice = msg(MsgId.NO_CONNECTION_YET)) }
        }
        drain?.kick(reset = true)
    }

    /** "Verwerfen". */
    fun discardQueued(id: String) {
        outbox?.remove(id) ?: return
        runCatching { outboxFiles?.delete(id) }
    }

    /** "Bearbeiten": out of the queue, back to the caller (text and files); the files stay until [releaseQueuedFiles]. */
    fun takeQueued(id: String): QueuedMessage? = outbox?.remove(id)

    fun releaseQueuedFiles(id: String) {
        runCatching { outboxFiles?.delete(id) }
    }

    /** One pass of the drain: [m] goes to the gateway; on success it leaves the queue. */
    private suspend fun deliverQueued(m: QueuedMessage): DeliveryResult {
        val ob = outbox ?: return DeliveryResult.Failed(msg(MsgId.QUEUE_UNAVAILABLE))
        val files = outboxFiles
        if (files == null && m.attachments.isNotEmpty()) return DeliveryResult.Failed(msg(MsgId.ATTACHMENT_UNREADABLE))
        // Read one by one while uploading (see submitTo), not all at once.
        val atts = QueuedFiles(m.attachments.map { it.displayName }) { i ->
            try {
                files!!.load(m.attachments[i])
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw AttachmentUnreadable(e)
            }
        }
        try {
            val open = _state.value.readOnly == null && currentConversation() == m.conversation
            if (open) deliverToOpenChat(m, atts) else deliverDetached(m, atts)
            ob.remove(m.id)
            runCatching { outboxFiles?.delete(m.id) }
            try { onDelivered(m) } catch (e: CancellationException) { throw e } catch (e: Exception) { /* a record that fails is not worth the delivery */ }
            return DeliveryResult.Sent
        } catch (e: CancellationException) {
            throw e
        } catch (e: AttachmentUnreadable) {
            return DeliveryResult.Failed(msg(MsgId.ATTACHMENT_UNREADABLE))
        } catch (e: OutOfMemoryError) {
            // An Error, not an Exception: without this the app would die in the background drain.
            return DeliveryResult.Failed(TOO_MANY_IMAGES)
        } catch (e: Exception) {
            return if (e.isConnectionProblem()) DeliveryResult.Offline else DeliveryResult.Failed(describe(e, msg(MsgId.SEND_FAILED)))
        }
    }

    /** The files of a queued message, read one at a time. */
    private class QueuedFiles(val names: List<String>, val at: suspend (Int) -> OutgoingAttachment)

    private class AttachmentUnreadable(cause: Throwable) : Exception(cause)

    /** The queued message belongs to the chat on screen: it ends up as an ordinary bubble in it. */
    private suspend fun deliverToOpenChat(m: QueuedMessage, atts: QueuedFiles) {
        val sid = ensureSession()
        if (m.sessionId == null) outbox?.bindDraft(profile, sid)
        if (_state.value.pending != null) flushPicks()
        val adm = submitTo(sid, m.text, atts.names.size, atts.at, m.id, null)
        val due = m.scheduledForMs
        val bubble = ChatItem.User(
            "l:${m.id}", m.text, atts.names,
            if (adm.queued && _state.value.chat.running) SendState.QUEUED else SendState.SENT,
            note = due?.let { ScheduleText.sentNote(it, clock(), SchedulePolicy.isLate(it, clock())) },
        )
        _state.update { s -> if (s.chat.items.any { it.id == bubble.id }) s else s.copy(chat = s.chat.copy(items = s.chat.items + bubble)) }
    }

    /** The user went to another chat while offline: send into the queued one without opening it. */
    private suspend fun deliverDetached(m: QueuedMessage, atts: QueuedFiles) {
        val existing = m.sessionId
        val snap = if (existing == null) backend.createSession(profile) else backend.resumeSession(profile, existing)
        val sid = existing ?: snap.sessionId
        if (existing == null) outbox?.bindDraft(profile, sid)
        try {
            submitTo(sid, m.text, atts.names.size, atts.at, m.id, null)
        } finally {
            snap.subscriptionId?.let { sub -> runCatching { backend.detach(sid, sub) } }
        }
    }

    private suspend fun ensureSession(): String {
        sessionId?.let { return it }
        return mutex.withLock {
            sessionId ?: run {
                val snap = backend.createSession(profile)
                subscriptionId = snap.subscriptionId
                _state.update { s ->
                    s.copy(
                        sessionId = snap.sessionId,
                        chat = s.chat.copy(
                            executionGeneration = snap.executionGeneration,
                            replayEpoch = snap.replayEpoch,
                            lastSeq = snap.lastSequence,
                            revision = snap.revision,
                            selection = snap.selection,
                        ),
                    )
                }
                startEvents(snap.sessionId)
                // Messages planned in this new chat while it had no session yet now have one.
                scheduled?.bindDraft(profile, snap.sessionId)
                snap.sessionId
            }
        }
    }

    private fun setUserState(localId: String, st: SendState, error: UiText?) = _state.update { s ->
        s.copy(
            chat = s.chat.copy(
                items = s.chat.items.map { if (it.id == localId && it is ChatItem.User) it.copy(sendState = st, error = error) else it },
            ),
        )
    }

    // ---- "/" commands ------------------------------------------------------------------------------------------------------

    /**
     * Loads the profile's command list unless it is there ([force] = "Neu laden"). Failure keeps what we had; the composer
     * then still lets commands through (the gateway decides) and only the suggestions are missing.
     */
    suspend fun loadSlashCatalog(force: Boolean = false) {
        if (!force && _slash.value.catalog != null) return
        if (!slashLock.tryLock()) return
        try {
            _slash.update { it.copy(loading = true, error = null) }
            try {
                _slash.value = SlashCatalogState(catalog = backend.commandCatalog(profile, sessionId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _slash.update { it.copy(loading = false, error = describe(e, msg(MsgId.LOAD_COMMANDS_FAILED))) }
            }
        } finally {
            slashLock.unlock()
        }
    }

    /**
     * Runs [line] if it is a "/" command. Anything that is not one (a path, a lone slash) comes back as
     * [CommandResult.NotACommand] and is sent as an ordinary message by the caller. Nothing about a command goes through
     * `prompt.submit` unless the gateway itself answers with a prompt to run (skills, `/plan`).
     */
    suspend fun command(line: String): CommandResult {
        val cmd = parseSlashInput(line) ?: return CommandResult.NotACommand
        // Offline only the app's own "/new" works; commands are never queued (they would run hours late, out of context).
        if (outbox != null && connection.value !is ConnectionState.Connected) {
            val local = _slash.value.catalog?.canonical(cmd.name) ?: SlashCatalog.LOCAL_ALIASES[cmd.name] ?: cmd.name
            if (local != "new") return CommandResult.Failed(msg(MsgId.COMMANDS_ONLINE_ONLY))
        }
        if (_slash.value.catalog == null) loadSlashCatalog()
        val cat = _slash.value.catalog
        val name = (cat?.canonical(cmd.name) ?: SlashCatalog.LOCAL_ALIASES[cmd.name] ?: cmd.name)
        // The two the app answers itself: a new chat is opened here, never "the current session replaced" on the server.
        if (name == "new") return CommandResult.NewChat
        if (name == "restart") return CommandResult.RestartRequested
        if (name == "update") return CommandResult.UpdateRequested
        if (_state.value.readOnly != null) return CommandResult.Failed(msg(MsgId.CHAT_READ_ONLY))
        if (name == "queue") {
            // The server marks `/queue` slash_exec:false, so the app does it: while a turn runs the message goes out with
            // `queued:true` (the server holds it behind the turn, never steers with it); otherwise it is an ordinary message.
            if (cmd.arg.isBlank()) return CommandResult.Failed(msg(MsgId.QUEUE_USAGE))
            send(cmd.arg, queued = _state.value.chat.running)
            return CommandResult.Handled
        }
        if (name == "compress") return compress(cmd.arg)
        if (cat != null && !cat.isKnown(cmd.name)) return CommandResult.Unknown(cmd.name)
        if (cat != null && cat.find(cmd.name) == null) {
            addSystem("/$name", msg(MsgId.COMMAND_TERMINAL_ONLY), isError = true)
            return CommandResult.Handled
        }
        val sid = try {
            ensureSession()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return CommandResult.Failed(describe(e, msg(MsgId.COMMAND_SEND_FAILED)))
        }
        return execute(sid, cmd.name, cmd.arg, cat != null, depth = 0)
    }

    private suspend fun execute(sid: String, name: String, arg: String, catalogKnown: Boolean, depth: Int): CommandResult {
        val shown = "/$name" + if (arg.isBlank()) "" else " $arg"
        val outcome = try {
            try {
                backend.slashExec(profile, sid, shown)
            } catch (e: RpcException) {
                // 4018: the worker hands skill / pending-input commands back to the dispatcher.
                if (e.code == 4018) backend.commandDispatch(profile, sid, name, arg) else throw e
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            if (e.code == 4001 && e.reason == "unsupported_command") {
                // Known to the catalog but not runnable here, or (no catalog) not a command of this server at all.
                return if (catalogKnown) {
                    addSystem("/$name", msg(MsgId.COMMAND_TERMINAL_ONLY), isError = true)
                    CommandResult.Handled
                } else {
                    CommandResult.Unknown(name)
                }
            }
            addSystem("/$name", describe(e, msg(MsgId.COMMAND_FAILED)), isError = true)
            return CommandResult.Handled
        } catch (e: Exception) {
            return CommandResult.Failed(describe(e, msg(MsgId.COMMAND_SEND_FAILED)))
        }
        return when (outcome) {
            is SlashOutcome.Output -> {
                addSystem("/$name", UiText.Joined(listOfNotNull(outcome.text, outcome.warning?.let { verbatim(it) }), "\n\n"))
                CommandResult.Handled
            }
            is SlashOutcome.Turn -> {
                outcome.notice?.let { addSystem(null, verbatim(it)) }
                // The turn is an ordinary one from here on: streaming, busy dot, interrupt, "fertig" push.
                if (outcome.message.isBlank()) CommandResult.Handled else {
                    send(outcome.message, shownAs = outcome.display ?: shown)
                    CommandResult.Handled
                }
            }
            is SlashOutcome.Prefill -> CommandResult.Prefill(outcome.text)
            is SlashOutcome.Alias ->
                if (depth >= 1 || outcome.target.isBlank()) {
                    addSystem("/$name", msg(MsgId.ALIAS_NO_TARGET), isError = true)
                    CommandResult.Handled
                } else {
                    val t = parseSlashInput(outcome.target.let { if (it.startsWith("/")) it else "/$it" })
                    if (t == null) CommandResult.Unknown(name) else execute(sid, t.name, t.arg, catalogKnown, depth + 1)
                }
        }
    }

    /**
     * `/compress [Thema]` and the chat menu's "Gespräch komprimieren": `session.mutate` `compress` (the server is
     * `slash_exec:false` for it, and the old `session.compress` RPC does not exist on the canonical listener), fenced like a
     * model pick. [focus] is the raw argument text (topic, `--preview`, `here N`); the server parses it. The answer becomes one
     * short line in the chat. While Kiro answers nothing is sent: [CommandResult.Failed] gives the line back to the
     * composer. Same session afterwards, so the chat stays open as it is.
     */
    suspend fun compress(focus: String = ""): CommandResult {
        if (_state.value.readOnly != null) return CommandResult.Failed(msg(MsgId.CHAT_READ_ONLY))
        if (_state.value.chat.running) return CommandResult.Failed(COMPRESS_BUSY)
        if (sessionId == null) { // a chat that never got a word has nothing to compress
            addSystem(null, CompressResult.Noop.text())
            return CommandResult.Handled
        }
        flushPicks() // a model pick still waiting goes first, so the summary is made with the model the user chose
        var result: CompressResult? = null
        val outcome = pickLock.withLock {
            if (_state.value.chat.running) return@withLock MutateOutcome.Deferred
            mutate(
                "compress", Rpc.compressPayload(focus),
                conflictText = msg(MsgId.COMPRESS_CONFLICT),
                failure = ::compressFailure,
                onResult = { result = it.compress },
            )
        }
        when (outcome) {
            MutateOutcome.Applied -> addSystem(null, (result ?: CompressResult.Done(null, null, null, null)).text())
            MutateOutcome.Deferred -> return CommandResult.Failed(COMPRESS_BUSY)
            is MutateOutcome.Failed -> addSystem(null, outcome.text, isError = true)
        }
        return CommandResult.Handled
    }

    /** Never the gateway's bare "internal error": say what was tried. */
    private fun compressFailure(e: Exception): UiText = when (e) {
        is RpcException -> {
            val m = e.message.orEmpty().trim()
            if (m.isBlank() || m.contains("internal error", ignoreCase = true)) msg(MsgId.COMPRESS_FAILED_SERVER)
            else msg(MsgId.COMPRESS_FAILED_WITH, m)
        }
        else -> describe(e, msg(MsgId.COMPRESS_FAILED))
    }

    private fun addSystem(title: String?, text: UiText, isError: Boolean = false) {
        val item = ChatItem.System("s:${newSubmissionId()}", title, text, isError)
        _state.update { s -> s.copy(chat = s.chat.copy(items = s.chat.items + item)) }
    }

    /** A note from the app itself (e.g. the server restart), shown like a command answer. */
    fun note(title: String?, text: UiText, isError: Boolean = false) = addSystem(title, text, isError)

    // ---- controlling the turn -------------------------------------------------------------------------------------------

    suspend fun interrupt() {
        val sid = sessionId ?: return
        try {
            backend.interrupt(profile, sid, _state.value.chat.executionGeneration)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = describe(e, msg(MsgId.INTERRUPT_FAILED))) }
        }
    }

    /** Redirect the running turn with a correction instead of queueing a new prompt. False: not taken, the caller keeps the text. */
    suspend fun steer(text: String): Boolean {
        val sid = sessionId ?: return false
        val clean = text.trim()
        if (clean.isEmpty()) return false
        return try {
            val verdict = backend.steer(profile, sid, _state.value.chat.executionGeneration, clean)
            if (verdict == "rejected") {
                _state.update { it.copy(error = msg(MsgId.STEER_REJECTED)) }
                false
            } else {
                val id = "l:steer:${newSubmissionId()}"
                _state.update { s -> s.copy(chat = s.chat.copy(items = s.chat.items + ChatItem.User(id, clean, sendState = SendState.SENT))) }
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = describe(e, msg(MsgId.STEER_FAILED))) }
            false
        }
    }

    /** Answers a clarify question (free text or a choice) or an approval (the server's choice string). */
    suspend fun answer(prompt: ChatItem.Prompt, answer: String) {
        val sid = sessionId ?: return
        try {
            if (prompt.isApproval) backend.answerApproval(profile, sid, prompt, answer) else backend.answerClarify(profile, sid, prompt, answer)
            _state.update { s -> s.copy(chat = ChatReducer.settlePrompt(s.chat, prompt.id.removePrefix("p:"), answer)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            // Someone else answered, the turn ended, or the prompt timed out: show the card as closed.
            _state.update { s -> s.copy(chat = ChatReducer.settlePrompt(s.chat, prompt.id.removePrefix("p:"), null), error = msg(MsgId.PROMPT_CLOSED)) }
        } catch (e: Exception) {
            _state.update { it.copy(error = describe(e, msg(MsgId.ANSWER_SEND_FAILED))) }
        }
    }

    // ---- model and thinking depth of this chat ----------------------------------------------------------------------------

    /**
     * Loads the profile's catalogue unless it is already there ([force] = "Neu laden" when the sheet opens; the old
     * list stays visible meanwhile). Failure keeps what we had and leaves a short text in [catalog].
     */
    suspend fun loadCatalog(force: Boolean = false) {
        if (!force && _catalog.value.catalog != null) return
        if (!catalogLock.tryLock()) return // already loading
        try {
            _catalog.update { it.copy(loading = true, error = null) }
            try {
                val c = backend.modelOptions(profile)
                rawCatalog = c
                _catalog.value = CatalogState(catalog = offer(c))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _catalog.update { it.copy(loading = false, error = describe(e, msg(MsgId.LOAD_MODELS_FAILED))) }
            }
        } finally {
            catalogLock.unlock()
        }
    }

    /** 0.13: "Offer in chat" changed: the loaded catalogue is narrowed again (no request). */
    fun reapplyOffer() {
        val raw = rawCatalog ?: return
        _catalog.update { it.copy(catalog = offer(raw)) }
    }

    /** Picks [option] for this chat only. Applied at once, queued behind a running turn, or held until the first message. */
    suspend fun pickModel(option: ModelOption) {
        _state.update { s -> s.copy(pending = (s.pending ?: ModelSelection()).copy(model = option.id, provider = option.provider), modelNotice = null) }
        flushPicks()
    }

    suspend fun pickEffort(effort: String) {
        _state.update { s -> s.copy(pending = (s.pending ?: ModelSelection()).copy(effort = effort), modelNotice = null) }
        flushPicks()
    }

    fun dismissModelNotice() = _state.update { it.copy(modelNotice = null) }

    /**
     * "Live-Gespräch" (0.9): an empty new chat with [option]/[effort] queued as picks, exactly like a pick in the model sheet of
     * a new chat (per session, never `config.set`). No network: the picks wait in [ChatScreenState.pending] and also go out
     * before the first message if [warmSession] did not get through. A turn that runs in the chat shown so far is NOT
     * interrupted: it only stops being followed here and stays on the server (like "Neues Gespräch").
     */
    suspend fun openFresh(option: ModelOption?, effort: String?) {
        open(null)
        val picks = ModelSelection(model = option?.id, provider = option?.provider, effort = effort)
        if (picks.model != null || picks.effort != null) _state.update { it.copy(pending = picks, modelNotice = null) }
    }

    /**
     * Creates the session of a fresh chat right away and sends the queued picks, so model and depth are in place before the
     * first spoken sentence arrives (the first turn then only pays for the answer). True: session exists and nothing is left
     * queued. False: the connection was not there; the first message does the same later, nothing is lost.
     */
    suspend fun warmSession(): Boolean = try {
        ensureSession()
        flushPicks()
        _state.value.pending == null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /**
     * A live conversation that ended before anybody said anything leaves an empty open session on the server (it would show up
     * as "Neues Gespräch" in the list): it is deleted and the chat goes back to an empty draft. Only a session that never carried
     * a message, no turn and nothing queued; anything else stays. True when it was deleted.
     */
    suspend fun discardEmptySession(): Boolean {
        val s = _state.value
        val sid = s.sessionId ?: return false
        if (s.readOnly != null || s.chat.items.isNotEmpty() || s.chat.running) return false
        if (outbox?.items?.value?.any { it.profile == profile && it.conversation == conversationKey(sid) } == true) return false
        if ((scheduled?.countIn(profile, conversationKey(sid)) ?: 0) > 0) return false
        // Fenced like any change of the session; while still attached, so a refusal leaves the chat as it was.
        val closed = pickLock.withLock { mutate("delete", kotlinx.serialization.json.JsonObject(emptyMap())) == MutateOutcome.Applied }
        if (closed) open(null) // detaches and shows an empty draft
        return closed
    }

    private sealed interface MutateOutcome {
        data object Applied : MutateOutcome
        /** The gateway is mid-turn or the fences moved again: keep the pick and try after the turn. */
        data object Deferred : MutateOutcome
        data class Failed(val text: UiText) : MutateOutcome
    }

    /** Sends queued picks (model first, then depth) when there is a session and no turn is running. */
    private suspend fun flushPicks() = pickLock.withLock {
        var rounds = 0
        while (rounds++ < 4) {
            val s = _state.value
            val p = s.pending ?: return@withLock
            if (s.sessionId == null || s.chat.running) return@withLock // nothing to send to yet / wait for the turn
            _state.update { it.copy(modelBusy = true) }
            var stop = false
            try {
                if (p.model != null && p.provider != null) {
                    when (val o = mutate("model", Rpc.modelPayload(p.model, p.provider))) {
                        MutateOutcome.Applied -> settle { q -> if (q.model == p.model && q.provider == p.provider) q.copy(model = null, provider = null) else q }
                        MutateOutcome.Deferred -> stop = true
                        is MutateOutcome.Failed -> { settle { q -> q.copy(model = null, provider = null) }; fail(o.text); stop = true }
                    }
                }
                if (!stop && p.effort != null) {
                    when (val o = mutate("reasoning", Rpc.effortPayload(p.effort))) {
                        MutateOutcome.Applied -> settle { q -> if (q.effort == p.effort) q.copy(effort = null) else q }
                        MutateOutcome.Deferred -> stop = true
                        is MutateOutcome.Failed -> { settle { q -> q.copy(effort = null) }; fail(o.text); stop = true }
                    }
                }
            } finally {
                _state.update { it.copy(modelBusy = false) }
            }
            if (stop) return@withLock
        }
    }

    /** Clears what was just sent from the queue; a newer pick made meanwhile stays. */
    private fun settle(change: (ModelSelection) -> ModelSelection) = _state.update { s ->
        val q = s.pending ?: return@update s
        s.copy(pending = change(q).takeUnless { it.model == null && it.effort == null })
    }

    private fun fail(text: UiText) = _state.update { it.copy(modelNotice = text) }

    /**
     * One `session.mutate`, fenced by the last revision/generation we saw. On `revision_conflict` the error carries the
     * fresh values: retry exactly once with them. Busy or a second conflict is not an error, the pick just waits.
     */
    private suspend fun mutate(
        operation: String,
        payload: kotlinx.serialization.json.JsonObject,
        conflictText: UiText = msg(MsgId.MODEL_CONFLICT),
        failure: (Exception) -> UiText = { describe(it, msg(MsgId.MODEL_PICK_FAILED)) },
        onResult: (MutateResult) -> Unit = {},
    ): MutateOutcome {
        val sid = sessionId ?: return MutateOutcome.Deferred
        var attempt = 0
        while (true) {
            val c = _state.value.chat
            try {
                val r = backend.mutate(profile, sid, operation, payload, c.revision, c.executionGeneration, newRequestId())
                _state.update { it.copy(chat = ChatReducer.applyMutation(it.chat, r)) }
                onResult(r)
                return MutateOutcome.Applied
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                val reason = e.reason.orEmpty()
                if (e.code == 4001 && reason.contains("conflict")) {
                    val d = e.data as? kotlinx.serialization.json.JsonObject
                    _state.update { s ->
                        s.copy(chat = s.chat.copy(
                            revision = maxOf(s.chat.revision, d?.long("revision") ?: 0),
                            executionGeneration = maxOf(s.chat.executionGeneration, d?.long("execution_generation") ?: 0),
                        ))
                    }
                    if (attempt++ == 0) continue
                    // Still moving: a turn started in between. While one runs the pick waits; otherwise tell the user.
                    return if (_state.value.chat.running) MutateOutcome.Deferred else MutateOutcome.Failed(conflictText)
                }
                if (reason.contains("busy") || e.message.orEmpty().contains("busy")) return MutateOutcome.Deferred
                return MutateOutcome.Failed(failure(e))
            } catch (e: Exception) {
                return MutateOutcome.Failed(failure(e))
            }
        }
    }

    private fun describe(e: Exception, fallback: UiText): UiText = when (e) {
        is NotConnectedException, is ConnectionLostException -> msg(MsgId.NO_CONNECTION_THEN, fallback)
        is RpcException -> e.message?.takeIf { it.isNotBlank() }?.let { msg(MsgId.REASON_COLON, fallback, it) } ?: fallback
        is AuthException -> msg(MsgId.AUTH_EXPIRED)
        else -> fallback
    }
}

private val COMPRESS_BUSY: UiText = msg(MsgId.COMPRESS_BUSY)
