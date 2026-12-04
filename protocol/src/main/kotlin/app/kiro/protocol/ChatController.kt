package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** What the user attaches to a message; bytes are already read and size-checked by the UI layer. */
sealed interface OutgoingAttachment {
    val displayName: String

    /** Sent through `image.attach_bytes`; the model sees the picture. */
    data class Image(override val displayName: String, val base64: String) : OutgoingAttachment

    /** Sent through `file.attach`; the prompt gets the returned `@file:` reference. */
    data class File(override val displayName: String, val dataUrl: String) : OutgoingAttachment
}

data class ChatScreenState(
    val chat: ChatState = ChatState(),
    val sessionId: String? = null,
    val loading: Boolean = false,
    /** Short German text for a transient problem (shown as a snackbar-like banner); null when fine. */
    val error: String? = null,
    val syncing: Boolean = false,
    val historyCursor: String? = null,
    val olderLoading: Boolean = false,
)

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
    private val newSubmissionId: () -> String = { UUID.randomUUID().toString() },
) {
    private val _state = MutableStateFlow(ChatScreenState())
    val state: StateFlow<ChatScreenState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var subscriptionId: String? = null
    private var eventsJob: Job? = null
    private var connectionJob: Job? = null
    private var lastSeenLink = -1

    /** Opening failed (no connection yet): the next connect must load instead of replay. */
    @Volatile private var needsLoad = false

    /** Sends that failed and can be retried: local item id -> (text, attachments, submissionId). */
    private val retryable = mutableMapOf<String, Triple<String, List<OutgoingAttachment>, String>>()

    val sessionId: String? get() = _state.value.sessionId

    /** Starts watching events and reconnects. Call once. */
    fun attach() {
        if (connectionJob != null) return
        connectionJob = scope.launch {
            connection.collect { c ->
                if (c is ConnectionState.Connected) {
                    val first = lastSeenLink < 0
                    val reconnected = !first && c.link != lastSeenLink
                    lastSeenLink = c.link
                    if (reconnected || needsLoad) resync()
                }
            }
        }
    }

    fun detachController() {
        connectionJob?.cancel(); connectionJob = null
        eventsJob?.cancel(); eventsJob = null
    }

    /** Opens an existing session ([sessionId]) or an empty draft (null). */
    suspend fun open(sessionId: String?) = mutex.withLock {
        eventsJob?.cancel()
        retryable.clear()
        subscriptionId?.let { sub -> this.sessionId?.let { s -> runCatching { backend.detach(s, sub) } } }
        subscriptionId = null
        needsLoad = false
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
            _state.update { it.copy(loading = false, error = describe(e, "Gespräch konnte nicht geladen werden")) }
        }
    }

    private fun startEvents(sessionId: String) {
        eventsJob?.cancel()
        // UNDISPATCHED: subscribe before this returns, so the first events of a turn started right after are not lost.
        eventsJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            events.filter { it.sessionId == sessionId }.collect { ev ->
                _state.update { s -> s.copy(chat = ChatReducer.reduce(s.chat, ev)) }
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
                s.copy(chat = ChatReducer.applySnapshot(folded, snap), loading = false, syncing = false)
            }
        } else {
            val page = backend.transcript(profile, sessionId)
            _state.update { s ->
                val history = ChatReducer.fromTranscript(page.rows)
                val queued = snap.pending.filter { it.status == "queued" && it.text.isNotBlank() }
                    .map { ChatItem.User("q:${it.admissionId}", it.text, sendState = SendState.QUEUED) }
                // Local sends that never made it (or are still in flight) stay visible after the rebuild.
                val localOpen = s.chat.items.filter {
                    it is ChatItem.User && (it.sendState == SendState.SENDING || it.sendState == SendState.FAILED)
                }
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
                _state.update { it.copy(syncing = false, error = describe(e, "Abgleich nach Verbindungsabbruch fehlgeschlagen")) }
            }
        }
    }

    /** Pull-to-refresh / "Neu laden". */
    suspend fun reload() = mutex.withLock {
        val sid = sessionId ?: return@withLock
        try {
            loadSession(sid, rebuild = true)
            _state.update { it.copy(error = null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = describe(e, "Neu laden fehlgeschlagen")) }
        }
    }

    suspend fun loadOlder() {
        val cursor = _state.value.historyCursor ?: return
        val sid = sessionId ?: return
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
            _state.update { it.copy(olderLoading = false, error = describe(e, "Ältere Nachrichten konnten nicht geladen werden")) }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    // ---- sending -------------------------------------------------------------------------------------------------------

    /**
     * Sends a message. While a turn runs the gateway queues it (verified: `status:"queued"`), so this is also the
     * "send during streaming" path. Returns when the gateway accepted (or refused) the prompt.
     */
    suspend fun send(text: String, attachments: List<OutgoingAttachment> = emptyList()) {
        val clean = text.trim()
        if (clean.isEmpty() && attachments.isEmpty()) return
        val submissionId = newSubmissionId()
        val localId = "l:$submissionId"
        _state.update { s ->
            s.copy(
                chat = s.chat.copy(
                    items = s.chat.items + ChatItem.User(localId, clean, attachments.map { it.displayName }, SendState.SENDING),
                ),
                error = null,
            )
        }
        deliver(localId, clean, attachments, submissionId)
    }

    suspend fun retry(localId: String) {
        val (text, atts, sub) = retryable[localId] ?: return
        setUserState(localId, SendState.SENDING, null)
        deliver(localId, text, atts, sub)
    }

    private suspend fun deliver(localId: String, text: String, attachments: List<OutgoingAttachment>, submissionId: String) {
        retryable[localId] = Triple(text, attachments, submissionId)
        try {
            val sid = ensureSession()
            val images = mutableListOf<StagedImage>()
            val refs = mutableListOf<String>()
            for (a in attachments) {
                when (a) {
                    is OutgoingAttachment.Image -> images += backend.attachImage(profile, sid, a.base64, a.displayName)
                    is OutgoingAttachment.File -> refs += backend.attachFile(profile, sid, a.dataUrl, a.displayName).refText
                }
            }
            val body = listOf(text).plus(refs).filter { it.isNotBlank() }.joinToString("\n")
                .ifBlank { "Siehe Anhang." }
            val adm = backend.submit(profile, sid, body, submissionId, images)
            retryable.remove(localId)
            setUserState(localId, if (adm.queued && _state.value.chat.running) SendState.QUEUED else SendState.SENT, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setUserState(localId, SendState.FAILED, describe(e, "Senden fehlgeschlagen"))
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
                        ),
                    )
                }
                startEvents(snap.sessionId)
                snap.sessionId
            }
        }
    }

    private fun setUserState(localId: String, st: SendState, error: String?) = _state.update { s ->
        s.copy(
            chat = s.chat.copy(
                items = s.chat.items.map { if (it.id == localId && it is ChatItem.User) it.copy(sendState = st, error = error) else it },
            ),
        )
    }

    // ---- controlling the turn -------------------------------------------------------------------------------------------

    suspend fun interrupt() {
        val sid = sessionId ?: return
        try {
            backend.interrupt(profile, sid, _state.value.chat.executionGeneration)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = describe(e, "Abbrechen fehlgeschlagen")) }
        }
    }

    /** Redirect the running turn with a correction instead of queueing a new prompt. */
    suspend fun steer(text: String) {
        val sid = sessionId ?: return
        val clean = text.trim()
        if (clean.isEmpty()) return
        try {
            val verdict = backend.steer(profile, sid, _state.value.chat.executionGeneration, clean)
            if (verdict == "rejected") {
                _state.update { it.copy(error = "Der Agent hat die Korrektur abgelehnt") }
            } else {
                val id = "l:steer:${newSubmissionId()}"
                _state.update { s -> s.copy(chat = s.chat.copy(items = s.chat.items + ChatItem.User(id, clean, sendState = SendState.SENT))) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = describe(e, "Korrektur fehlgeschlagen")) }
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
            _state.update { s -> s.copy(chat = ChatReducer.settlePrompt(s.chat, prompt.id.removePrefix("p:"), null), error = "Frage ist nicht mehr offen") }
        } catch (e: Exception) {
            _state.update { it.copy(error = describe(e, "Antwort konnte nicht gesendet werden")) }
        }
    }

    private fun describe(e: Exception, fallback: String): String = when (e) {
        is NotConnectedException, is ConnectionLostException -> "Keine Verbindung – $fallback"
        is RpcException -> e.message?.takeIf { it.isNotBlank() }?.let { "$fallback: $it" } ?: fallback
        is AuthException -> "Anmeldung abgelaufen"
        else -> fallback
    }
}
