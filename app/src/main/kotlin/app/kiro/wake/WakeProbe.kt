package app.kiro.wake

import android.os.Handler
import android.os.Looper
import app.kiro.voice.PcmSource
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The "Testen" button of "Hey Kiro" (0.7): the microphone listens only while the test sheet is on screen, shows a level, and for
 * every try says at which of the three thresholds (niedrig / mittel / hoch) the word would have been recognised. All three run
 * side by side on the same audio, so one spoken word tells the whole story. Nothing is stored or sent: the audio exists only in the
 * frame buffer of the probe thread, the same as for the real listener.
 */

/** One 100 ms frame: how loud (0..1), whether it sounds like speech, and which thresholds fired on it. */
data class ProbeFrame(val level: Float, val speech: Boolean, val hits: Set<WakeThreshold>)

/** What a finished try looked like. */
sealed interface ProbeEvent {
    /** "Hey Kiro" was recognised at these thresholds (at least one). */
    data class Detected(val at: Set<WakeThreshold>) : ProbeEvent

    /** Something was spoken (about [speechMs]) but no threshold recognised the word. */
    data class Missed(val speechMs: Int) : ProbeEvent
}

object ProbeLevel {
    /** RMS of [n] samples as 0..1 on a dB scale from -60 dB (quiet room) to -20 dB (loud speech). */
    fun of(pcm: ShortArray, n: Int): Float {
        val count = minOf(n, pcm.size)
        if (count <= 0) return 0f
        var sum = 0.0
        for (i in 0 until count) { val v = pcm[i] / 32768.0; sum += v * v }
        val rms = sqrt(sum / count)
        if (rms <= 1e-6) return 0f
        val db = 20 * log10(rms)
        return (((db + 60) / 40).coerceIn(0.0, 1.0)).toFloat()
    }
}

/** Decides "somebody is speaking" from the levels: louder than the room's own noise (tracked slowly) and clearly above silence. */
class SpeechGate {
    private var floor = 0.15f

    fun isSpeech(level: Float): Boolean {
        floor = if (level < floor) level else floor + (level - floor) * 0.01f
        return level > floor + 0.18f && level > 0.30f
    }
}

/**
 * Turns frames into tries. A try ends one second after the first threshold fired (the other thresholds may fire a little
 * later: they are merged) or, if nothing fired, when the speech stopped for 0.6 s (or after 5 s of speech). Pure; one frame is
 * 100 ms.
 */
class ProbeTracker(private val hitWindow: Int = 10, private val quietFrames: Int = 6, private val minSpeech: Int = 3, private val maxSpeech: Int = 50) {
    private var voiced = 0
    private var silent = 0
    private var hitAge: Int? = null
    private val hits = mutableSetOf<WakeThreshold>()

    fun onFrame(f: ProbeFrame): ProbeEvent? {
        if (f.hits.isNotEmpty()) {
            if (hitAge == null) hitAge = 0
            hits += f.hits
        }
        hitAge?.let { age ->
            if (f.speech) voiced++
            val next = age + 1
            hitAge = next
            if (next >= hitWindow) {
                val done = ProbeEvent.Detected(hits.toSet())
                reset()
                return done
            }
            return null
        }
        if (f.speech) {
            voiced++; silent = 0
            if (voiced >= maxSpeech) return missed()
        } else if (voiced > 0) {
            silent++
            if (silent >= quietFrames) return missed()
        }
        return null
    }

    private fun missed(): ProbeEvent? {
        val ms = voiced * 100
        val enough = voiced >= minSpeech
        reset()
        return if (enough) ProbeEvent.Missed(ms) else null
    }

    private fun reset() { voiced = 0; silent = 0; hitAge = null; hits.clear() }
}

/** The engines of one probe run (one per threshold) fed with the same frames. Never throws. */
class ProbeSession(private val engines: List<Pair<WakeThreshold, KeywordEngine>>, private val gate: SpeechGate = SpeechGate()) {
    fun feed(pcm: ShortArray, n: Int): ProbeFrame {
        val level = ProbeLevel.of(pcm, n)
        val hit = mutableSetOf<WakeThreshold>()
        for ((t, e) in engines) if (runCatching { e.accept(pcm, n) }.getOrDefault(false)) hit += t
        return ProbeFrame(level, gate.isSpeech(level), hit)
    }

    fun close() { for ((_, e) in engines) runCatching { e.close() } }
}

/** The microphone side of the test; [start] returns at once, [stop] closes the microphone. */
interface WakeProbing {
    /** [onFrame] / [onEvent] / [onFailed] arrive on the main thread. */
    fun start(onFrame: (ProbeFrame) -> Unit, onEvent: (ProbeEvent) -> Unit, onFailed: (String) -> Unit)
    fun stop()
}

class AudioWakeProbe(
    private val engine: (WakeThreshold) -> KeywordEngine?,
    private val source: () -> PcmSource,
    private val main: (() -> Unit) -> Unit = { r -> Handler(Looper.getMainLooper()).post(r) },
    private val frameSamples: Int = AudioWakeListener.FRAME_SAMPLES,
    /** Where [stop] closes the microphone and joins the loop: never the caller's (main) thread. */
    private val background: (() -> Unit) -> Unit = { r -> Thread(r, "kiro-wake-test-stop").apply { isDaemon = true }.start() },
) : WakeProbing {
    private class Run {
        @Volatile var active = true
        @Volatile var src: PcmSource? = null
        var thread: Thread? = null
    }

    private val lock = Any()
    private var run: Run? = null

    override fun start(onFrame: (ProbeFrame) -> Unit, onEvent: (ProbeEvent) -> Unit, onFailed: (String) -> Unit) {
        synchronized(lock) {
            if (run?.active == true) return
            val r = Run()
            run = r
            val t = Thread({ loop(r, onFrame, onEvent, onFailed) }, "kiro-wake-test").apply { isDaemon = true }
            r.thread = t
            try {
                t.start()
            } catch (e: Throwable) {
                run = null
                main { onFailed("Der Test lässt sich nicht starten.") }
            }
        }
    }

    private fun loop(r: Run, onFrame: (ProbeFrame) -> Unit, onEvent: (ProbeEvent) -> Unit, onFailed: (String) -> Unit) {
        var session: ProbeSession? = null
        var src: PcmSource? = null
        fun fail(text: String) { if (r.active) main { if (r.active) onFailed(text) } }
        try {
            val engines = ArrayList<Pair<WakeThreshold, KeywordEngine>>()
            var broken = false
            for (t in WakeThreshold.entries) {
                val e = try { engine(t) } catch (x: Throwable) { null }
                if (e == null) { broken = true; break }
                engines += t to e
            }
            session = ProbeSession(engines)
            if (broken) { fail("Die Erkennung von „Hey Kiro“ ist auf diesem Handy nicht verfügbar."); return }
            src = source()
            r.src = src
            try { src.open() } catch (x: Throwable) { fail("Das Mikrofon lässt sich gerade nicht öffnen."); return }
            if (!r.active) return
            val tracker = ProbeTracker()
            val frame = ShortArray(frameSamples)
            while (r.active) {
                val n = src.read(frame)
                if (n < 0) { fail("Das Mikrofon ist gerade nicht verfügbar."); return }
                if (n == 0 || !r.active) continue
                val pf = session.feed(frame, n)
                val ev = tracker.onFrame(pf)
                main { if (r.active) { runCatching { onFrame(pf) }; if (ev != null) runCatching { onEvent(ev) } } }
            }
        } catch (t: Throwable) {
            fail("Der Test ist gerade gestört.")
        } finally {
            r.active = false
            runCatching { src?.close() }
            runCatching { session?.close() }
        }
    }

    /**
     * Returns at once (it is called on the main thread when the app goes to the background or the sheet closes): the probe is
     * marked as ended here, closing the microphone and waiting for the loop to end happen on a short-lived background thread.
     */
    override fun stop() {
        val r = synchronized(lock) { run.also { run = null } } ?: return
        r.active = false
        try {
            background {
                runCatching { r.src?.close() }
                runCatching { r.thread?.join(1_500L) }
            }
        } catch (e: Throwable) {
            runCatching { r.src?.close() } // the loop's own cleanup follows anyway
        }
    }
}

/** One line of the test list: the n-th try and what it did. */
data class ProbeAttempt(val number: Int, val event: ProbeEvent) {
    /** "niedrig ✓  mittel ✗  hoch ✗" for a detected try. */
    fun summary(): String = when (event) {
        is ProbeEvent.Detected -> WakeThreshold.entries.joinToString("   ") { "${it.label} ${if (it in event.at) "✓" else "✗"}" }
        is ProbeEvent.Missed -> "Gesprochen, aber bei keiner Stufe als „Hey Kiro“ erkannt"
    }
}

/** What the sheet shows. */
data class WakeTestState(
    val running: Boolean = false,
    val level: Float = 0f,
    val speech: Boolean = false,
    val attempts: List<ProbeAttempt> = emptyList(),
    val error: String? = null,
) {
    /** All tries so far, recognised or not: the "Y" of "X von Y erkannt". */
    val total: Int get() = attempts.size

    /** How many of the tries [threshold] recognised (a missed try counts for no threshold): the "X" of "X von Y erkannt". */
    fun recognizedAt(threshold: WakeThreshold): Int = attempts.count { val e = it.event; e is ProbeEvent.Detected && threshold in e.at }

    /**
     * The strictest threshold among those that recognise the most tries (fewest false starts for the same result), or null when
     * no threshold recognised any try. Missed tries are not skipped: they count in [total], so "alle erkannt" is only said when it is true.
     */
    val bestThreshold: WakeThreshold?
        get() {
            val most = WakeThreshold.entries.maxOf { recognizedAt(it) }
            if (most == 0) return null
            return WakeThreshold.entries.reversed().first { recognizedAt(it) == most }
        }
}

/** Starts and stops the probe and keeps what the sheet shows. Main thread only; [onActive] tells the listener to step aside. */
class WakeTester(private val probe: WakeProbing, private val onActive: (Boolean) -> Unit = {}) {
    private val _state = MutableStateFlow(WakeTestState())
    val state: StateFlow<WakeTestState> = _state.asStateFlow()
    private var counter = 0

    fun start() {
        if (_state.value.running) return
        counter = 0
        _state.value = WakeTestState(running = true)
        onActive(true)
        probe.start(
            onFrame = { f -> _state.value = _state.value.copy(level = f.level, speech = f.speech) },
            onEvent = { e -> _state.value = _state.value.copy(attempts = (_state.value.attempts + ProbeAttempt(++counter, e)).takeLast(MAX_ATTEMPTS)) },
            onFailed = { msg -> stopInternal(); _state.value = _state.value.copy(running = false, level = 0f, speech = false, error = msg) },
        )
    }

    fun stop() {
        if (!_state.value.running) return
        stopInternal()
        _state.value = _state.value.copy(running = false, level = 0f, speech = false)
    }

    private fun stopInternal() {
        runCatching { probe.stop() }
        runCatching { onActive(false) }
    }

    companion object {
        const val MAX_ATTEMPTS = 12
    }
}
