package app.kiro.wake

import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.voice.PcmSource

/** When the activation word listens: only on the charger (default when switched on) or all the time. */
enum class WakeMode(val code: String, @StringRes private val labelRes: Int) {
    CHARGING("charging", R.string.wake_mode_charging),
    ALWAYS("always", R.string.wake_mode_always);

    val label: String get() = Lang.s(labelRes)

    companion object {
        fun of(code: String?) = entries.firstOrNull { it.code == code } ?: CHARGING
    }
}

/**
 * How easily the keyword spotter says yes. The value is the spotter's own acceptance threshold, so a LOW threshold reacts
 * more readily (and mistakes more) and a HIGH one wants it clearly. Calibrated on synthetic speech only: the real
 * balance needs a real voice on the phone (see docs/KWS-0.6.md).
 */
enum class WakeThreshold(val code: String, @StringRes private val labelRes: Int, val value: Float) {
    LOW("low", R.string.wake_threshold_low, 0.10f),
    MEDIUM("medium", R.string.wake_threshold_medium, 0.18f),
    HIGH("high", R.string.wake_threshold_high, 0.30f);

    val label: String get() = Lang.s(labelRes)

    companion object {
        fun of(code: String?) = entries.firstOrNull { it.code == code } ?: MEDIUM
    }
}

/** The settings the activation word reads; [app.kiro.data.Settings] stores them, tests fake them. */
interface WakeConfig {
    /** Default OFF. */
    var wakeEnabled: Boolean
    var wakeMode: WakeMode

    /** "Auch bei gesperrtem Handy", default OFF. */
    var wakeWhenLocked: Boolean
    var wakeThreshold: WakeThreshold

    /** How often it started a conversation that nobody used. Only counted here, never sent. */
    var wakeFalseStarts: Int
}

/** What a recognised "Hey Kiro" leads to. */
sealed interface WakeAction {
    /** Talk. */
    data object Converse : WakeAction

    /** The phone is locked and "Auch bei gesperrtem Handy" is off, or the app lock would ask: a sound and "Entsperren, um mit Kiro zu reden", no conversation. */
    data object PromptUnlock : WakeAction
}

object WakePolicy {
    /** Should the microphone be listening for the keyword right now? [conversation]: the talk mode has the microphone. */
    fun shouldListen(enabled: Boolean, signedIn: Boolean, mode: WakeMode, charging: Boolean, paused: Boolean, conversation: Boolean): Boolean =
        enabled && signedIn && !paused && !conversation && (mode == WakeMode.ALWAYS || charging)

    /** [appLocked]: the app's own fingerprint lock is on and would ask now. It beats \"Auch bei gesperrtem Handy\". */
    fun onDetected(locked: Boolean, whenLocked: Boolean, appLocked: Boolean = false): WakeAction =
        if (appLocked || (locked && !whenLocked)) WakeAction.PromptUnlock else WakeAction.Converse
}

/** Looks at 16 kHz mono frames and says when "Hey Kiro" was spoken. One engine belongs to one listening run. */
interface KeywordEngine {
    /** [n] samples of [pcm]; true once the keyword was heard. Never throws. */
    fun accept(pcm: ShortArray, n: Int): Boolean
    fun close()
}

/** The microphone side of the activation word. [start] returns at once; everything else happens off the main thread. */
interface WakeListening {
    /** [onDetected] and [onFailed] are called on the main thread. */
    fun start(threshold: WakeThreshold, onDetected: () -> Unit, onFailed: (String) -> Unit)

    /** The microphone is closed when this returns. */
    fun stop()
}

/**
 * Reads the microphone in short frames on a thread of its own and hands them to a [KeywordEngine]. Audio exists only in the
 * one reusable frame buffer: nothing is written anywhere, nothing is sent, and until the keyword is heard nothing leaves
 * this loop. Trouble (no engine, no microphone, device lost) is reported, never thrown.
 */
class AudioWakeListener(
    private val engine: (WakeThreshold) -> KeywordEngine?,
    private val source: () -> PcmSource,
    private val main: (() -> Unit) -> Unit = { r -> Handler(Looper.getMainLooper()).post(r) },
    private val frameSamples: Int = FRAME_SAMPLES,
) : WakeListening {
    private class Run {
        @Volatile var active = true
        @Volatile var src: PcmSource? = null
        var thread: Thread? = null
    }

    private val lock = Any()
    private var run: Run? = null

    override fun start(threshold: WakeThreshold, onDetected: () -> Unit, onFailed: (String) -> Unit) {
        synchronized(lock) {
            if (run?.active == true) return
            val r = Run()
            run = r
            val t = Thread({ loop(r, threshold, onDetected, onFailed) }, "kiro-wake").apply { isDaemon = true }
            r.thread = t
            try {
                t.start()
            } catch (e: Throwable) {
                run = null
                main { onFailed(Lang.s(R.string.wake_failed_start)) }
            }
        }
    }

    private fun loop(r: Run, threshold: WakeThreshold, onDetected: () -> Unit, onFailed: (String) -> Unit) {
        var eng: KeywordEngine? = null
        var src: PcmSource? = null
        try {
            eng = try { engine(threshold) } catch (t: Throwable) { null }
            if (eng == null) {
                if (r.active) main { if (r.active) onFailed(Lang.s(R.string.wake_failed_engine)) }
                return
            }
            src = source()
            r.src = src
            try {
                src.open()
            } catch (t: Throwable) {
                if (r.active) main { if (r.active) onFailed(Lang.s(R.string.voice_mic_open_failed)) }
                return
            }
            if (!r.active) return // stopped while the microphone was opening
            val frame = ShortArray(frameSamples)
            while (r.active) {
                val n = src.read(frame)
                if (n < 0) {
                    if (r.active) main { if (r.active) onFailed(Lang.s(R.string.wake_failed_mic_lost)) }
                    return
                }
                if (n == 0 || !r.active) continue
                if (eng.accept(frame, n)) {
                    r.active = false
                    // The microphone goes first, then the main thread hears about it: the recognizer may open its own next.
                    runCatching { src.close() }
                    main { onDetected() }
                    return
                }
            }
        } catch (t: Throwable) {
            // Never let anything leave this thread.
            if (r.active) main { if (r.active) onFailed(Lang.s(R.string.wake_failed_broken)) }
        } finally {
            r.active = false
            runCatching { src?.close() }
            runCatching { eng?.close() }
        }
    }

    override fun stop() {
        val r = synchronized(lock) { run.also { run = null } } ?: return
        r.active = false
        runCatching { r.src?.close() } // also wakes a blocked read()
        runCatching { r.thread?.join(JOIN_MS) }
    }

    companion object {
        /** 100 ms at 16 kHz. */
        const val FRAME_SAMPLES = 1_600
        private const val JOIN_MS = 1_500L
    }
}
