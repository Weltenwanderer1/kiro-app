package app.kiro.voice.local

import app.kiro.i18n.Lang
import app.kiro.R
import app.kiro.voice.PcmSource
import app.kiro.voice.VoiceEvent
import app.kiro.voice.VoiceListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Turns one utterance (16 kHz mono floats in [-1, 1]) into text. [close] frees the native model. */
interface SpeechDecoder {
    fun decode(samples: FloatArray, sampleRate: Int): String
    fun close()
}

/**
 * The recognizer of the phone, loaded on first use and kept for as long as the conversation lasts. Loading a model of several
 * hundred MB takes seconds, so [preload] starts it while the first sentence is still being spoken. Decoding is serialised on
 * one thread ([decodeDispatcher]); everything native stays off the main thread.
 */
class LocalAsr(
    private val create: () -> SpeechDecoder,
    private val decodeDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {
    // Its own scope: the model must be closed even when the conversation's scope is already gone.
    private val scope = CoroutineScope(SupervisorJob() + decodeDispatcher)
    private var loading: Deferred<SpeechDecoder?>? = null
    private var decoder: SpeechDecoder? = null
    private var released = false

    /** The load error of the last try (for logs; the user gets a plain sentence). */
    @Volatile var loadError: Throwable? = null
        private set

    /** Starts loading unless it already has; returns the pending result (null = could not be loaded). */
    @Synchronized
    fun preload(): Deferred<SpeechDecoder?> {
        loading?.let { return it }
        if (released) return CompletableDeferred<SpeechDecoder?>(null)
        val d = scope.async {
            try {
                val dec = create()
                val gone = synchronized(this@LocalAsr) { if (released) true else { decoder = dec; false } }
                if (gone) { runCatching { dec.close() }; null } else dec
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                loadError = t
                null
            }
        }
        loading = d
        return d
    }

    /** Text of [samples], or null when the model is not usable (failed to load or to decode). */
    suspend fun decode(samples: FloatArray, sampleRate: Int): String? {
        val dec = preload().await() ?: return null
        return withContext(decodeDispatcher) {
            try { dec.decode(samples, sampleRate) } catch (c: CancellationException) { throw c } catch (t: Throwable) { loadError = t; null }
        }
    }

    fun release() {
        val d: SpeechDecoder?
        synchronized(this) {
            released = true
            loading?.cancel(); loading = null
            d = decoder; decoder = null
        }
        // On the decode thread: a running decode finishes first, then the native model is freed.
        if (d != null) scope.launch { runCatching { d.close() } }
    }
}

/** What one utterance cost, for the log. */
data class LocalTiming(val audioMs: Int, val silenceWaitMs: Int, val loadWaitMs: Long, val decodeMs: Long, val chars: Int)

/**
 * Listening with the model on the phone: records until Silero-VAD says the user stopped talking (the pause is the setting,
 * [UtteranceEndpointer.silenceMs]), then transcribes just that stretch of speech with Whisper/Parakeet. Nothing leaves the phone
 * and the audio lives in memory for the length of one utterance (never written anywhere).
 *
 * Contract as [VoiceListener]: called on the main thread, events come back on it, nothing is thrown. A model that cannot be used
 * is reported as [VoiceEvent.ListenFailed] with `unavailable = true` so a [FailoverListener] can step in.
 */
class LocalListener(
    private val scope: CoroutineScope,
    private val asr: LocalAsr,
    private val source: () -> PcmSource,
    private val detector: () -> SpeechDetector,
    private val silenceMs: () -> Int = { UtteranceEndpointer.DEFAULT_SILENCE_MS },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::nanoTime,
    private val onTiming: (LocalTiming) -> Unit = {},
) : VoiceListener {
    private var job: Job? = null
    private var gen = 0

    @Volatile private var finishRequested = false

    override fun start(sink: (VoiceEvent) -> Unit) {
        job?.cancel()
        val g = ++gen
        finishRequested = false
        asr.preload() // loads while the user starts to talk
        fun fromIo(e: VoiceEvent) { scope.launch { if (g == gen) sink(e) } }
        fun onMain(e: VoiceEvent) { if (g == gen) sink(e) }
        job = scope.launch {
            try {
                capture(g, ::fromIo, ::onMain)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                onMain(failure(t))
            }
        }
    }

    private class Captured(val decision: UtteranceEndpointer.Decision, val pcm: ShortArray, val silenceWaitMs: Int, val audioMs: Int)

    private suspend fun capture(g: Int, fromIo: (VoiceEvent) -> Unit, onMain: (VoiceEvent) -> Unit) {
        val rec = withContext(io) {
            val src = source()
            val rate = src.sampleRate
            val det = detector()
            val ep = UtteranceEndpointer(silenceMs = UtteranceEndpointer.clampSilence(silenceMs()))
            val chunks = ArrayList<ShortArray>()
            try {
                src.open()
                val buf = ShortArray(CHUNK)
                var result = UtteranceEndpointer.Decision.CONTINUE
                while (isActive && g == gen) {
                    val n = src.read(buf)
                    if (n < 0) throw IllegalStateException("Mikrofon liefert keine Daten")
                    if (n == 0) continue
                    chunks += buf.copyOf(n)
                    val ms = 1_000 * n / rate
                    val d = ep.feed(det.isSpeech(buf, n), ms)
                    if (d == UtteranceEndpointer.Decision.SPEECH_STARTED) fromIo(VoiceEvent.Partial("…"))
                    if (d == UtteranceEndpointer.Decision.END || d == UtteranceEndpointer.Decision.NO_SPEECH) { result = d; break }
                    if (finishRequested) { result = if (ep.heardSpeech) UtteranceEndpointer.Decision.END else UtteranceEndpointer.Decision.NO_SPEECH; break }
                }
                // Only the speech with a little air around it goes to the recognizer, not the waiting before or the pause after.
                val from = maxOf(0, ep.startedAtMs - PRE_ROLL_MS) * rate / 1_000
                val to = minOf(ep.elapsedMs, ep.lastSpeechEndMs + POST_ROLL_MS) * rate / 1_000
                Captured(result, slice(chunks, from, to), (ep.elapsedMs - ep.lastSpeechEndMs).coerceAtLeast(0), ep.elapsedMs)
            } finally {
                runCatching { det.close() }
                src.close() // the microphone is free again, whatever happened
            }
        }
        if (g != gen) return
        if (rec.decision != UtteranceEndpointer.Decision.END || rec.pcm.isEmpty()) { onMain(VoiceEvent.NoSpeech); return }
        onMain(VoiceEvent.Recognizing)
        val samples = FloatArray(rec.pcm.size) { rec.pcm[it] / 32768f }
        val t0 = clock()
        val ready = asr.preload().await() != null
        val t1 = clock()
        val text = if (ready) asr.decode(samples, SAMPLE_RATE) else null
        val t2 = clock()
        if (g != gen) return
        if (text == null) {
            onMain(VoiceEvent.ListenFailed(Lang.s(R.string.speech_local_unavailable), fatal = false, unavailable = true))
            return
        }
        onTiming(LocalTiming(rec.audioMs, rec.silenceWaitMs, (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, text.length))
        val clean = text.trim()
        onMain(if (clean.isEmpty()) VoiceEvent.NoSpeech else VoiceEvent.Heard(clean))
    }

    private fun failure(t: Throwable): VoiceEvent = when (t) {
        is SecurityException -> VoiceEvent.ListenFailed(Lang.s(R.string.voice_mic_permission_missing), fatal = true)
        else -> VoiceEvent.ListenFailed(Lang.s(R.string.voice_mic_open_failed), fatal = false)
    }

    override fun finish() { finishRequested = true }

    override fun cancel() {
        gen++
        job?.cancel(); job = null
    }

    override fun release() {
        cancel()
        asr.release()
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK = 1_024 // 64 ms: two Silero windows
        /** Silero flags speech about 0.3 s after the first sound (it wants a few windows), so the cut starts well before the flag. */
        const val PRE_ROLL_MS = 700
        const val POST_ROLL_MS = 400

        /** Samples [from, to) of the chunks laid end to end. */
        fun slice(chunks: List<ShortArray>, from: Int, to: Int): ShortArray {
            if (to <= from) return ShortArray(0)
            val out = ShortArray(to - from)
            var pos = 0
            var w = 0
            for (c in chunks) {
                val end = pos + c.size
                if (end > from && pos < to) {
                    val a = maxOf(from, pos) - pos
                    val b = minOf(to, end) - pos
                    System.arraycopy(c, a, out, w, b - a)
                    w += b - a
                }
                pos = end
                if (pos >= to) break
            }
            return if (w == out.size) out else out.copyOf(w)
        }
    }
}

/**
 * Runs [primary] and, if it reports itself unavailable, continues with the listener [fallback] builds (Android's recognizer or
 * the server): the user is told once, the conversation goes on without a tap.
 */
class FailoverListener(
    private val primary: VoiceListener,
    private val fallback: () -> VoiceListener,
    /** What the user is told when the fallback takes over; null = the standard sentence in the app language. */
    notice: String? = null,
) : VoiceListener {
    private val custom = notice
    private val notice: String get() = custom ?: Lang.s(R.string.speech_local_fallback)
    private var active: VoiceListener = primary
    private var switched = false

    override fun start(sink: (VoiceEvent) -> Unit) {
        active.start { e ->
            if (!switched && e is VoiceEvent.ListenFailed && e.unavailable) {
                switched = true
                runCatching { primary.cancel() }
                runCatching { primary.release() }
                active = try { fallback() } catch (t: Throwable) { null } ?: run { sink(VoiceEvent.ListenFailed(notice, fatal = false)); return@start }
                sink(VoiceEvent.Notice(notice))
                active.start(sink)
            } else {
                sink(e)
            }
        }
    }

    override fun finish() = active.finish()
    override fun cancel() = active.cancel()

    override fun release() {
        runCatching { primary.release() }
        if (active !== primary) runCatching { active.release() }
    }

    override fun downloadModel() = active.downloadModel()
}
