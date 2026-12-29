package app.kiro.voice

import app.kiro.i18n.Lang
import app.kiro.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Where a conversation came from: a tap in the app (screen on) or the activation word (no screen). */
enum class Origin { APP, WAKE }

/** Why a conversation is over. Only the ones that need something from the user (a problem) leave a notification behind. */
enum class EndReason {
    /** "Beenden", the spoken "Tschüss Kiro"/"Ende", or the user leaving the talk mode. */
    USER,

    /** Two minutes without anyone speaking while the app was not on screen. */
    IDLE,

    /** A call (or another app) took the audio focus. */
    FOCUS,

    /** Signed out. */
    SIGN_OUT,

    /** The microphone, the recognizer or sending failed while nobody was looking: [EndInfo.notice] says which. */
    PROBLEM,

    /** The headless start found no connection to the server. */
    NO_CONNECTION,

    /** The app went to the background and Android did not let the foreground service start: no microphone without it. */
    NO_BACKGROUND,
}

data class EndInfo(val reason: EndReason, val notice: String?)

/** What the screens and the notification need to know about "the" conversation (there is at most one). */
data class HostState(
    val active: Boolean = false,
    val ui: VoiceUi = VoiceUi(),
    val profile: String? = null,
    val origin: Origin = Origin.APP,
    /** Set when the last conversation ended; null while one runs. */
    val ended: EndInfo? = null,
)

/** No headset button handling (tests, and the default). */
object NoHeadsetButtons : HeadsetButtons {
    override fun open(onPress: () -> Unit) = Unit
    override fun close() = Unit
}

/** The foreground service (type microphone) that lets the microphone stay open when the screen is off. */
interface ServiceLink {
    /** Asks for the service to run. Only works while the app is visible (Android's rule for microphone services). */
    fun ensureRunning()

    /** The service really is in the foreground right now. */
    val foreground: Boolean
}

/** The short sounds: heard, over, did not work. All best effort. */
interface Chime {
    fun ack()
    fun ending()
    fun problem()

    /** 0.9.9: "speak now". Plays once, when the microphone of an activation-word conversation really is open (the [ack] comes earlier). */
    fun ready() {}
}

/** Notices for the case that nobody looks at the screen. Contents are fixed sentences, never what was said. */
interface HeyKiroNotifier {
    fun problem(text: String)
    fun unlockHint()

    /** 0.16: Kiro updated itself; "Hey Kiro" listens again once the app was opened. */
    fun reopen() {}

    /** 0.9.9: "Live-Gespräch beendet", a fixed sentence that goes away by itself after a few seconds. */
    fun ended() {}
}

/** Holds the gateway connection open while a conversation needs it (the app normally lets it go in the background). */
interface GatewayHold {
    fun hold()
    fun release()
}

/** Tells when something else (a call) takes the audio. [open] returns the handle that gives the focus back, or null. */
interface FocusWatch {
    fun open(onLost: () -> Unit): AutoCloseable?
}

/**
 * Owns the one conversation of the process: the app's talk mode and the "Hey Kiro" conversation are the same thing, only
 * started differently. It outlives the screen: with the app in the background the foreground service keeps the process
 * and the microphone alive, the gateway connection is held open, and the conversation ends by itself when nobody speaks
 * for [idleMs], when a call takes the audio, on "Beenden", on a spoken farewell, or when something fails.
 *
 * Everything runs on the scope's (main) thread. Nothing here stores audio; the recognizer and the speaker are the
 * existing [VoiceKit] halves.
 */
class ConversationHost(
    private val scope: CoroutineScope,
    /** Somebody is signed in (there is a gateway session to talk through). */
    private val ready: () -> Boolean,
    private val kit: (CoroutineScope) -> VoiceKit,
    private val chat: (profile: String) -> VoiceChat,
    private val awaitConnected: suspend (timeoutMs: Long) -> Boolean,
    /**
     * 0.9.7, the activation word only: opens the live conversation's chat (a NEW chat with the live model and depth of the settings,
     * the same start as the live button) once the connection is there. Runs without any screen.
     */
    private val openLive: suspend (profile: String) -> Unit,
    private val handsFree: () -> Boolean,
    private val bargeIn: () -> Boolean,
    private val micAllowed: () -> Boolean,
    private val service: ServiceLink,
    private val gateway: GatewayHold,
    private val chime: Chime,
    private val focus: FocusWatch,
    private val notifier: HeyKiroNotifier,
    /** The headset's button while a conversation runs (0.7): a short press is a tap. */
    private val headset: HeadsetButtons = NoHeadsetButtons,
    /** A conversation started by the activation word that never heard anyone: counted on the phone only. */
    private val onFalseStart: () -> Unit = {},
    /** The conversation started or ended: the keyword listener decides again whether the microphone is its. */
    private val onChange: () -> Unit = {},
    /** 0.9.7: the activation word's live conversation is over; a chat that never got a word is removed again. */
    private val closeLive: (profile: String) -> Unit = {},
    private val idleMs: Long = IDLE_MS,
    private val connectMs: Long = CONNECT_MS,
    private val gapMs: Long = GAP_MS,
    /** Per-turn timings of the conversations this host runs (0.9). */
    private val latency: VoiceLatencyLog? = null,
) {
    private val _state = MutableStateFlow(HostState())
    val state: StateFlow<HostState> = _state.asStateFlow()

    val active: Boolean get() = _state.value.active

    private var conv: VoiceConversation? = null
    private var convScope: CoroutineScope? = null
    private var focusHandle: AutoCloseable? = null
    private var idleJob: Job? = null
    private var background = false
    private var pending: EndReason? = null
    private var heardAny = false
    private var readySounded = false
    private var finished = false
    private var origin = Origin.APP
    private var endNotice: String? = null
    /** The agent whose live chat this host opened for a wake conversation: [closeLive] is owed for it. */
    private var liveProfile: String? = null

    /** Opens the conversation. False: there is one already, nobody is signed in, or the microphone is not allowed. */
    fun begin(profile: String, origin: Origin): Boolean {
        if (_state.value.active) return false
        if (!ready() || !micAllowed()) return false
        this.origin = origin
        finished = false
        pending = null
        endNotice = null
        heardAny = false
        readySounded = false
        val parent = scope.coroutineContext[Job]
        val cs = CoroutineScope(scope.coroutineContext.minusKey(Job) + SupervisorJob(parent))
        convScope = cs
        val k = try {
            kit(cs)
        } catch (t: Throwable) {
            cs.cancel(); convScope = null
            return false
        }
        val c = VoiceConversation(
            cs, chat(profile), k.listener, k.speaker,
            // Nobody can tap after "Hey Kiro": the conversation always listens again by itself.
            handsFree = origin == Origin.WAKE || handsFree(), bargeIn = bargeIn(), bargeDetector = k.bargeDetector,
            onEnded = { finish() }, latency = latency,
        )
        conv = c
        _state.value = HostState(active = true, ui = c.ui.value, profile = profile, origin = origin)
        gateway.hold()
        runCatching { service.ensureRunning() }
        focusHandle = runCatching { focus.open { end(EndReason.FOCUS) } }.getOrNull()
        c.post(VoiceEvent.SetBackground(background))
        runCatching { headset.open { tap() } }
        cs.launch { c.ui.collect { u -> onUi(u) } }
        if (origin == Origin.WAKE) {
            runCatching { chime.ack() }
            cs.launch { startHeadless(profile, c) }
        } else {
            c.start()
        }
        onChange()
        return true
    }

    private suspend fun startHeadless(profile: String, c: VoiceConversation) {
        if (!awaitConnected(connectMs)) {
            pending = EndReason.NO_CONNECTION
            endNotice = Lang.s(R.string.voice_end_no_connection)
            if (_state.value.active && conv === c) c.end()
            return
        }
        // Owed from here on: whatever happens next, finish() hands the chat back to closeLive.
        liveProfile = profile
        runCatching { openLive(profile) }
        // Ended while the live chat was being opened (call, sign-out, "Beenden" within a blink): nothing more to start. finish() has
        // already handed the chat back once, but its warm-up may have begun after that, so it is handed back again (harmless twice).
        if (!_state.value.active || conv !== c) { runCatching { closeLive(profile) }; return }
        delay(gapMs) // the confirmation sound must not be what the recognizer hears first
        c.start()
    }

    private fun closeLiveChat() {
        val p = liveProfile ?: return
        liveProfile = null
        runCatching { closeLive(p) }
    }

    private fun onUi(u: VoiceUi) {
        if (u.phase == Phase.THINKING || u.partial.isNotBlank()) heardAny = true
        // The confirmation tone came when the keyword was heard, up to a few seconds before the microphone opened (model list,
        // gap). "Speak now" follows with the first listening of this start, never in the later rounds.
        if (u.phase == Phase.LISTENING && origin == Origin.WAKE && !readySounded) {
            readySounded = true
            runCatching { chime.ready() }
        }
        _state.update { if (it.active) it.copy(ui = u) else it }
        // The two minutes run only while nobody looks at the app and nothing is being said, thought or read out.
        val quiet = u.background && (u.phase == Phase.LISTENING || u.phase == Phase.PAUSED) && u.partial.isBlank() && !u.recognizing
        if (quiet) {
            if (idleJob == null) idleJob = convScope?.launch { delay(idleMs); end(EndReason.IDLE) }
        } else {
            idleJob?.cancel(); idleJob = null
        }
    }

    // ---- what the screens call ------------------------------------------------------------------------------------------

    fun tap() { conv?.tap() }
    fun setHandsFree(on: Boolean) { conv?.setHandsFree(on) }
    fun setBargeIn(on: Boolean) { conv?.setBargeIn(on) }
    fun acceptModelOffer() { conv?.acceptModelOffer() }

    /** Ends the conversation; [reason] decides the sound and whether a notification is left. */
    fun end(reason: EndReason = EndReason.USER) {
        val c = conv ?: return
        if (finished) return
        if (pending == null) pending = reason
        if (reason == EndReason.IDLE) c.post(VoiceEvent.IdleTimeout) else c.end()
    }

    /** The app came to the screen / went away. With no foreground service there is no microphone in the background. */
    fun setBackground(on: Boolean) {
        background = on
        conv?.post(VoiceEvent.SetBackground(on))
        if (on && _state.value.active && !service.foreground) end(EndReason.NO_BACKGROUND)
    }

    // ---- the end ----------------------------------------------------------------------------------------------------------

    private fun finish() {
        if (finished) return
        finished = true
        val ui = _state.value.ui
        val ended = conv?.ui?.value ?: ui
        val reason = pending ?: if (ended.notice != null) EndReason.PROBLEM else EndReason.USER
        val notice = endNotice ?: ended.notice
        if (ended.sent.isNotBlank()) heardAny = true
        idleJob?.cancel(); idleJob = null
        runCatching { focusHandle?.close() }
        focusHandle = null
        runCatching { gateway.release() }
        runCatching { headset.close() }
        val wasWake = origin == Origin.WAKE
        val unattended = background
        closeLiveChat()
        conv = null
        convScope?.cancel(); convScope = null
        _state.update { it.copy(active = false, ui = ended, ended = EndInfo(reason, notice)) }
        // A problem that nobody saw gets a sound and a notice; a calm end only a sound; a call that took over gets silence.
        when (reason) {
            EndReason.PROBLEM, EndReason.NO_CONNECTION -> {
                runCatching { chime.problem() }
                if (unattended || wasWake) runCatching { notifier.problem(notice ?: Lang.s(R.string.voice_end_default)) }
            }
            EndReason.IDLE, EndReason.USER -> if (unattended || wasWake) {
                runCatching { chime.ending() }
                runCatching { notifier.ended() } // the status line of the conversation says it is over (it goes by itself)
            }
            EndReason.FOCUS, EndReason.SIGN_OUT, EndReason.NO_BACKGROUND -> Unit
        }
        if (wasWake && !heardAny && reason != EndReason.FOCUS && reason != EndReason.SIGN_OUT) runCatching { onFalseStart() }
        runCatching { onChange() }
    }

    companion object {
        const val IDLE_MS = 120_000L
        const val CONNECT_MS = 10_000L
        const val GAP_MS = 350L
    }
}
