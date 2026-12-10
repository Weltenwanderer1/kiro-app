package app.kiro.voice

import app.kiro.i18n.text
import androidx.annotation.StringRes
import app.kiro.i18n.Lang
import app.kiro.R
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.SendState
import app.kiro.protocol.SpeechTextFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The chat the talk mode speaks into: the contact's [app.kiro.protocol.ChatController] in the app, a fake in tests. */
interface VoiceChat {
    val state: StateFlow<ChatScreenState>

    /** Sends a spoken turn (`voice_turn`); true = the gateway accepted it. */
    suspend fun sendVoice(text: String, interrupted: Boolean): Boolean
    suspend fun interrupt()
}

/**
 * The microphone side. All calls and all callbacks happen on the main thread; implementations must never throw
 * (they turn trouble into [VoiceEvent.ListenFailed]) and must have the microphone closed after [cancel]/[release].
 */
interface VoiceListener {
    /** Opens the microphone for one utterance; results arrive through [sink] ([VoiceEvent.Partial], [VoiceEvent.Heard], …). */
    fun start(sink: (VoiceEvent) -> Unit)

    /** The user says "that was it": stop recording and deliver what was heard. */
    fun finish()

    /** Stops listening without a result. */
    fun cancel()

    /** Frees everything; the listener is not used again. */
    fun release()

    /** Downloads the missing German offline language pack ([VoiceEvent.ModelOffer] announced it). */
    fun downloadModel() = Unit
}

/**
 * Listens while Kiro is reading and says when the user talks over it. [start] opens the detector microphone, [stop]
 * has it closed again when it returns (the recognizer opens its own right after). Neither throws; trouble means
 * "no barge-in" (silently). [onBargeIn] is called on the main thread, at most once per [start].
 */
interface BargeDetector {
    fun start(onBargeIn: () -> Unit)
    fun stop()
}

sealed interface SpeakerEvent {
    /** The first sound is playing. */
    data object Started : SpeakerEvent

    /** Everything was said and played out. */
    data object Finished : SpeakerEvent

    /** The reading failed (server, network, audio); [message] is for the user. The text stays in the chat. */
    data class Failed(val message: String) : SpeakerEvent
}

/** Reads one reply aloud. Callbacks arrive on the main thread; implementations never throw. */
interface Speaker {
    fun open(onEvent: (SpeakerEvent) -> Unit): SpeakerSession

    /**
     * Called as soon as a turn is sent, long before the first sentence exists: a speaker may use the wait for the answer
     * to open its connection (ticket + handshake are a few round trips). Must be harmless when no [open] follows.
     */
    fun warmUp() {}
}

interface SpeakerSession {
    /** More text of the reply (already filtered for speech). */
    fun feed(text: String)

    /** The reply is complete: say what is left, then report [SpeakerEvent.Finished]. */
    fun end()

    /** Silence now; the session is dead afterwards and reports nothing more. */
    fun cancel()
}

/**
 * Runs one talk-mode conversation: feeds [VoiceMachine], does what its effects ask (listen, send, speak, interrupt)
 * and turns the chat's event stream into speech (filtered, sentence by sentence). Everything happens on the scope's
 * (main) thread; [post] is the only entry point for callbacks and is re-entrancy safe.
 */
class VoiceConversation(
    private val scope: CoroutineScope,
    private val chat: VoiceChat,
    private val listener: VoiceListener,
    private val speaker: Speaker,
    handsFree: Boolean = true,
    bargeIn: Boolean = true,
    private val bargeDetector: BargeDetector? = null,
    private val idleFlushMs: Long = 1_200,
    private val noAnswerMs: Long = 25_000,
    private val speechDrainMs: Long = 180_000,
    private val onEnded: () -> Unit = {},
    /** Timings of every turn (0.9): where the time between "I stopped talking" and "Kiro talks" goes. Null: not measured. */
    private val latency: VoiceLatencyLog? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val _ui = MutableStateFlow(VoiceUi(handsFree = handsFree, bargeIn = bargeIn))
    val ui: StateFlow<VoiceUi> = _ui.asStateFlow()

    private val queue = ArrayDeque<VoiceEvent>()
    private var draining = false

    /** Bumped when a turn starts or is cut off: callbacks of an older turn are ignored. */
    private var turn = 0
    private var turnJob: Job? = null
    private var speakerSession: SpeakerSession? = null
    private var released = false
    private var trace = VoiceTurnTrace(clock) // milestones of the turn that is being spoken / awaited
    private var watch = 0 // bumped on every start/stop of the detector: a late callback of an older watch is ignored

    fun start() = post(VoiceEvent.Begin)
    fun tap() = post(VoiceEvent.Tap)
    fun end() = post(VoiceEvent.End)
    fun setHandsFree(on: Boolean) = post(VoiceEvent.SetHandsFree(on))
    fun setBargeIn(on: Boolean) = post(VoiceEvent.SetBargeIn(on))
    fun acceptModelOffer() = post(VoiceEvent.AcceptOffer)

    /** Entry for UI taps and for every platform callback. Main thread only. */
    fun post(e: VoiceEvent) {
        queue.addLast(e)
        if (draining) return
        draining = true
        try {
            while (queue.isNotEmpty()) handle(queue.removeFirst())
        } finally {
            draining = false
        }
    }

    private fun handle(e: VoiceEvent) {
        when (e) {
            VoiceEvent.Recognizing -> if (_ui.value.phase == Phase.LISTENING) trace.speechEnded()
            is VoiceEvent.Heard -> if (_ui.value.phase == Phase.LISTENING) trace.heard()
            else -> Unit
        }
        val step = try {
            VoiceMachine.reduce(_ui.value, e)
        } catch (t: Throwable) {
            // The machine is pure and total; if it ever throws, end cleanly rather than leave the microphone open.
            Step(_ui.value.copy(phase = Phase.ENDED, notice = Lang.s(R.string.voice_error_machine)), listOf(VoiceEffect.Release))
        }
        _ui.value = step.ui
        for (fx in step.effects) {
            try {
                run(fx)
            } catch (t: Throwable) {
                // An effect must never take the app down; the machine learns about it where it matters (see guard()).
            }
        }
    }

    private fun run(fx: VoiceEffect) {
        when (fx) {
            VoiceEffect.StartListening -> guard(R.string.voice_error_mic_start) { trace = VoiceTurnTrace(clock); listener.start(::post) }
            VoiceEffect.FinishListening -> guard(R.string.voice_error_record_finish) { listener.finish() }
            VoiceEffect.CancelListening -> runCatching { listener.cancel() }
            VoiceEffect.DownloadModel -> runCatching { listener.downloadModel() }
            is VoiceEffect.Submit -> startTurn(fx.text, fx.interrupted)
            VoiceEffect.StopReply -> stopReply()
            VoiceEffect.StartBargeWatch -> startWatch()
            VoiceEffect.StopBargeWatch -> stopWatch()
            VoiceEffect.Release -> release()
        }
    }

    private inline fun guard(@StringRes message: Int, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            post(VoiceEvent.ListenFailed(Lang.s(message), fatal = false))
        }
    }

    // ---- one turn: send, follow the answer, speak it ----------------------------------------------------------------------

    private fun startTurn(text: String, interrupted: Boolean) {
        val gen = ++turn
        turnJob?.cancel()
        turnJob = scope.launch {
            try {
                runTurn(gen, text, interrupted)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (gen == turn) post(VoiceEvent.ReplyFinished(Lang.s(R.string.voice_error_read_aloud_reply)))
            }
        }
    }

    private suspend fun runTurn(gen: Int, text: String, interrupted: Boolean) {
        val before = chat.state.value.chat.items
        val baseCount = before.size
        val baseLastId = before.lastOrNull()?.id

        val tr = trace
        speaker.warmUp() // the speech socket is opened while the model is still thinking
        val filter = SpeechTextFilter()
        var session: SpeakerSession? = null
        var speechDead = false
        val speechDone = CompletableDeferred<Unit>()
        val spokenLen = HashMap<String, Int>()
        var bubbleId: String? = null
        var seenRunning = false
        var sawAnswer = false
        var lastStatus: String? = null
        val outcome = CompletableDeferred<String?>() // null = turn over, text = give up with this notice

        fun speak(chunk: String) {
            if (chunk.isBlank() || speechDead || gen != turn) return
            tr.firstSentence()
            if (session == null) {
                session = speaker.open { ev ->
                    if (gen != turn) return@open
                    when (ev) {
                        SpeakerEvent.Started -> { tr.firstSound(); post(VoiceEvent.SpeechStarted) }
                        SpeakerEvent.Finished -> speechDone.complete(Unit)
                        is SpeakerEvent.Failed -> {
                            speechDead = true
                            post(VoiceEvent.Notice(ev.message))
                            speechDone.complete(Unit)
                        }
                    }
                }
                speakerSession = session
            }
            session?.feed(chunk)
        }

        var idleJob: Job? = null
        fun onState(s: ChatScreenState) {
            val items = s.chat.items
            // The list was rebuilt under us (reconnect, reload): item positions mean nothing any more. Stop feeding.
            val intact = items.size >= baseCount && (baseCount == 0 || items[baseCount - 1].id == baseLastId)
            if (intact) {
                val mine = items.drop(baseCount)
                mine.firstOrNull { it is ChatItem.User }?.let {
                    if ((it as ChatItem.User).sendState == SendState.FAILED) outcome.complete(it.error?.text() ?: Lang.s(R.string.voice_error_send_failed))
                }
                for (item in mine) {
                    if (item !is ChatItem.Assistant) continue
                    sawAnswer = true
                    lastStatus = item.status
                    if (bubbleId != null && bubbleId != item.id) speak(filter.finish())
                    bubbleId = item.id
                    val done = spokenLen[item.id] ?: 0
                    if (item.text.length > done) {
                        tr.firstToken()
                        speak(filter.feed(item.text.substring(done)))
                        spokenLen[item.id] = item.text.length
                    }
                }
            }
            if (s.chat.running) seenRunning = true
            // Over = the gateway says idle again after the turn began. A fast turn can slip by between two collected
            // states (StateFlow conflates), so an answer bubble of ours also proves it began.
            if ((seenRunning || sawAnswer) && !s.chat.running) outcome.complete(null)
            idleJob?.cancel()
            if (session != null && !speechDead) idleJob = scope.launch { delay(idleFlushMs); if (gen == turn) speak(filter.flushIdle()) }
        }

        val send = scope.launch {
            val ok = try {
                chat.sendVoice(text, interrupted)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                false
            }
            if (!ok) {
                // The chat bubble already carries the reason ("Keine Verbindung – …"); say the same here.
                val reason = chat.state.value.chat.items.drop(baseCount).filterIsInstance<ChatItem.User>().firstOrNull()?.error?.text()
                outcome.complete(reason ?: Lang.s(R.string.voice_error_send_failed_in_chat))
            } else {
                tr.submitted()
                // Accepted, but nothing starts: do not sit in "Denkt nach …" forever.
                delay(noAnswerMs)
                if (!seenRunning && !sawAnswer) outcome.complete(Lang.s(R.string.voice_error_no_answer))
            }
        }
        val collector = scope.launch { chat.state.collect { onState(it) } }
        try {
            val problem = outcome.await()
            if (gen != turn) return
            if (problem != null && !seenRunning && !sawAnswer) {
                // Never got going: the send failed (or nothing answered). Back to the user, no half-spoken reply.
                post(VoiceEvent.SubmitFailed(problem))
                return
            }
            collector.cancel()
            idleJob?.cancel()
            speak(filter.finish())
            val s = session
            var notice: String? = if (lastStatus == "error") Lang.s(R.string.voice_error_agent) else null
            if (s != null && !speechDead) {
                s.end()
                if (withTimeoutOrNull(speechDrainMs) { speechDone.await() } == null) {
                    s.cancel()
                    notice = notice ?: Lang.s(R.string.voice_error_read_aloud_slow)
                }
            }
            speakerSession = null
            if (gen == turn) post(VoiceEvent.ReplyFinished(notice))
        } finally {
            if (tr.claimPublish()) latency?.let { log -> runCatching { log.turn(tr.timing()) } }
            send.cancel(); collector.cancel(); idleJob?.cancel()
            // Whatever ended the turn (cancel included), the speaker must not keep talking on its own.
            session?.let { if (gen != turn || released) it.cancel() }
            if (speakerSession === session) speakerSession = null
        }
    }

    private fun stopReply() {
        turn++ // everything of the running turn is stale from now on
        turnJob?.cancel(); turnJob = null
        speakerSession?.let { runCatching { it.cancel() } }
        speakerSession = null
        if (chat.state.value.chat.running) {
            scope.launch { runCatching { chat.interrupt() } }
        }
    }

    private fun startWatch() {
        val d = bargeDetector ?: return
        val id = ++watch
        try {
            d.start { if (id == watch && !released) post(VoiceEvent.BargeIn) }
        } catch (t: Throwable) {
            // no detector, no barge-in: tapping still works
            watch++
        }
    }

    private fun stopWatch() {
        watch++
        runCatching { bargeDetector?.stop() }
    }

    private fun release() {
        if (released) return
        released = true
        stopWatch() // the detector microphone goes first
        turn++
        turnJob?.cancel(); turnJob = null
        runCatching { speakerSession?.cancel() }
        speakerSession = null
        runCatching { listener.cancel() }
        runCatching { listener.release() }
        // A turn that is still running on the server keeps running: leaving the talk mode must not kill a long task.
        runCatching { onEnded() }
    }
}
