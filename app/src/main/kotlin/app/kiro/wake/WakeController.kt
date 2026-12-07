package app.kiro.wake

import app.kiro.voice.Chime
import app.kiro.voice.HeyKiroNotifier
import app.kiro.voice.ServiceLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What "Hey Kiro" is doing right now. Drives the permanent notification and the line in the settings. */
enum class WakeState {
    /** Switched off (the default) or nobody is signed in. */
    OFF,

    /** "Nur beim Laden" and the phone is not charging: the microphone stays closed. */
    WAITING_FOR_CHARGER,

    /** The microphone listens for the keyword. */
    LISTENING,

    /** Paused with the notification button. */
    PAUSED,

    /** A conversation has the microphone; listening resumes when it is over. */
    CONVERSATION,

    /** The model or the microphone does not work on this phone (after several tries). */
    UNAVAILABLE,
}

/**
 * Decides when the keyword listener may have the microphone and what a recognised keyword leads to:
 * listening -> (keyword) -> conversation -> listening again. Main thread only.
 *
 * It never starts a foreground service from the background (Android forbids it for the microphone type): the service is
 * asked for only while [visible] says the app is on screen. After a reboot the app has to be opened once.
 */
class WakeController(
    private val scope: CoroutineScope,
    private val config: WakeConfig,
    private val signedIn: () -> Boolean,
    private val visible: () -> Boolean,
    private val charging: () -> Boolean,
    private val locked: () -> Boolean,
    /** The app's own fingerprint lock is on and would ask now (also true after the grace time in the background). */
    private val appLocked: () -> Boolean = { false },
    private val conversationActive: () -> Boolean,
    private val micAllowed: () -> Boolean,
    private val listener: WakeListening,
    private val service: ServiceLink,
    private val chime: Chime,
    private val notifier: HeyKiroNotifier,
    /** Starts the conversation of the activation word; false if it could not start. [limited]: the phone is locked. */
    private val converse: (limited: Boolean) -> Boolean,
    private val cooldownMs: Long = COOLDOWN_MS,
    private val afterConversationMs: Long = AFTER_CONVERSATION_MS,
    private val retryMs: Long = RETRY_MS,
) {
    private val _state = MutableStateFlow(WakeState.OFF)
    val state: StateFlow<WakeState> = _state.asStateFlow()

    /** Pausing is not stored: after a restart of the app the listener is on again (the switch is what persists). */
    private var paused = false
    private var capturing = false
    private var cooling = false
    private var coolJob: Job? = null
    private var failures = 0
    private var unavailable = false
    private var wasConversation = false
    private var lastFailure: String? = null
    private var testing = false
    private var keyboard = false

    /** The switch in the settings. */
    fun enable() {
        config.wakeEnabled = true
        paused = false
        unavailable = false
        failures = 0
        lastFailure = null
        refresh()
    }

    fun turnOff() {
        config.wakeEnabled = false
        paused = false
        refresh()
    }

    fun pause() { paused = true; refresh() }
    fun resume() { paused = false; refresh() }

    /**
     * The "Testen" sheet is open and owns the microphone: the listener steps aside until it is closed (0.7). Not stored: a restart
     * of the app never leaves it stuck.
     */
    fun setTesting(on: Boolean) {
        testing = on
        if (on) stopCapture()
        refresh()
    }

    /**
     * The soft keyboard is up (0.9). The microphone of the keyboard's voice typing (FUTO Keyboard, Gboard) is the one the user
     * wants then, and Android gives the microphone to the app with the screen on top when two apps capture at once, the other
     * one only gets silence ("Is your microphone blocked?" on FUTO's side): so the keyword listener lets go while the keyboard
     * is open and listens again when it closes (or the app leaves the screen). Not stored.
     */
    fun setKeyboardOpen(on: Boolean) {
        if (keyboard == on) return
        keyboard = on
        refresh()
    }

    /** The reason for the status line of the settings (see [WakeStatusText.diagnose]). */
    fun diagnose(notificationsAllowed: Boolean): WakeDiagnosis = WakeStatusText.diagnose(
        WakeFacts(
            enabled = config.wakeEnabled, signedIn = signedIn(), conversation = conversationActive(), micAllowed = micAllowed(),
            engineFailed = unavailable, lastFailure = lastFailure, paused = paused, mode = config.wakeMode, charging = charging(),
            serviceRunning = service.foreground, appVisible = visible(), notificationsAllowed = notificationsAllowed, testing = testing,
            keyboardOpen = keyboardHeld(),
        ),
    )

    /** The mode or the sensitivity changed: the running listener starts over with the new values. */
    fun settingsChanged() {
        stopCapture()
        refresh()
    }

    /** Re-evaluates everything: settings, charger, conversation, sign-in. Cheap; called whenever one of them may have changed. */
    fun refresh() {
        val wanted = config.wakeEnabled && signedIn()
        val conversation = conversationActive()
        if (wasConversation && !conversation) cool(afterConversationMs)
        wasConversation = conversation
        val target = when {
            !wanted -> WakeState.OFF
            conversation -> WakeState.CONVERSATION
            unavailable -> WakeState.UNAVAILABLE
            paused -> WakeState.PAUSED
            config.wakeMode == WakeMode.CHARGING && !charging() -> WakeState.WAITING_FOR_CHARGER
            else -> WakeState.LISTENING
        }
        if (wanted && !service.foreground && visible()) runCatching { service.ensureRunning() }
        val listen = target == WakeState.LISTENING && !cooling && !testing && !keyboardHeld() && micAllowed() && service.foreground
        if (!listen) stopCapture() else startCapture()
        _state.value = if (target == WakeState.LISTENING && !micAllowed()) WakeState.UNAVAILABLE else target
    }

    /** The keyboard counts only while the app is on screen: in the background the flag may be stale, and the microphone is the listener's again. */
    private fun keyboardHeld() = keyboard && visible()

    private fun startCapture() {
        if (capturing) return
        capturing = true
        listener.start(config.wakeThreshold, onDetected = ::onDetected, onFailed = ::onFailed)
    }

    private fun stopCapture() {
        if (!capturing) return
        capturing = false
        runCatching { listener.stop() }
    }

    private fun onFailed(message: String) {
        stopCapture()
        lastFailure = message
        failures++
        if (failures >= MAX_FAILURES) {
            unavailable = true
        } else {
            cool(retryMs)
        }
        refresh()
    }

    private fun onDetected() {
        stopCapture() // the microphone is closed before anything else may open one
        failures = 0
        val phoneLocked = locked()
        when (WakePolicy.onDetected(phoneLocked, config.wakeWhenLocked, appLocked = appLocked())) {
            WakeAction.PromptUnlock -> {
                runCatching { chime.ack() }
                runCatching { notifier.unlockHint() }
                cool(cooldownMs)
                refresh()
            }
            WakeAction.Converse -> {
                if (!converse(phoneLocked)) cool(cooldownMs)
                refresh()
            }
        }
    }

    /** No listening for [ms]: after a recognised keyword that was refused, after a failure, after our own end sound. */
    private fun cool(ms: Long) {
        cooling = true
        coolJob?.cancel()
        coolJob = scope.launch {
            delay(ms)
            cooling = false
            refresh()
        }
    }

    companion object {
        const val COOLDOWN_MS = 5_000L
        const val AFTER_CONVERSATION_MS = 1_500L
        const val RETRY_MS = 10_000L
        const val MAX_FAILURES = 5
    }
}
