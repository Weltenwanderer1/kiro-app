package app.kiro.voice

import app.kiro.protocol.AuthException
import app.kiro.protocol.ServerUnreachableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.sqrt

/** Decides from the loudness of consecutive audio chunks when an utterance starts and when it is over. */
class Endpointer(
    private val minThreshold: Double = 450.0,
    private val silenceMs: Int = 1_300,
    private val noSpeechMs: Int = 7_000,
    private val maxMs: Int = 30_000,
    private val calibrationMs: Int = 300,
) {
    enum class Decision { CONTINUE, SPEECH_STARTED, END, NO_SPEECH }

    private var elapsed = 0
    private var calibrated = 0
    private var floorSum = 0.0
    private var floorChunks = 0
    private var threshold = minThreshold
    private var heard = false
    private var silent = 0

    fun feed(rms: Double, chunkMs: Int): Decision {
        elapsed += chunkMs
        if (calibrated < calibrationMs) {
            // The first moments are the room's own noise: the speech threshold rides above it.
            calibrated += chunkMs
            floorSum += rms; floorChunks++
            if (calibrated >= calibrationMs) threshold = max(minThreshold, floorSum / floorChunks * 2.5)
            return Decision.CONTINUE
        }
        if (rms > threshold) {
            silent = 0
            if (!heard) { heard = true; return Decision.SPEECH_STARTED }
        } else if (heard) {
            silent += chunkMs
            if (silent >= silenceMs) return Decision.END
        }
        if (!heard && elapsed >= noSpeechMs) return Decision.NO_SPEECH
        if (elapsed >= maxMs) return if (heard) Decision.END else Decision.NO_SPEECH
        return Decision.CONTINUE
    }

    val heardSpeech: Boolean get() = heard

    companion object {
        fun rms(buf: ShortArray, n: Int): Double {
            if (n <= 0) return 0.0
            var sum = 0.0
            for (i in 0 until n) sum += buf[i].toDouble() * buf[i]
            return sqrt(sum / n)
        }
    }
}

/** 16 bit mono PCM wrapped as a WAV file, in memory only (nothing of the voice is ever written to disk). */
object Wav {
    fun encode(pcm: ByteArray, sampleRate: Int): ByteArray {
        val out = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        out.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        out.put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return out.array()
    }
}

/** Where the microphone samples come from; the Android implementation is [AudioRecordSource]. */
interface PcmSource {
    val sampleRate: Int

    /** Starts recording; throws [SecurityException] without the permission. */
    fun open()

    /** Blocks until [buf] has samples; returns how many, or -1 on error. */
    fun read(buf: ShortArray): Int
    fun close()
}

/**
 * Fallback for phones without an on-device recognizer: records one utterance (ends by itself after a pause), sends
 * only that one utterance to the own server's `/api/audio/transcribe`, and hands the text back. The audio lives in
 * memory for the length of one call.
 */
class RecordingListener(
    private val scope: CoroutineScope,
    private val transcribe: suspend (ByteArray) -> String,
    private val source: () -> PcmSource,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val endpointer: () -> Endpointer = { Endpointer() },
) : VoiceListener {
    private var job: Job? = null
    private var gen = 0

    @Volatile private var finishRequested = false

    override fun start(sink: (VoiceEvent) -> Unit) {
        job?.cancel()
        val g = ++gen
        finishRequested = false
        // From the recording thread: hop to the main thread first. Everywhere else we already are on it.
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

    private suspend fun capture(g: Int, fromIo: (VoiceEvent) -> Unit, onMain: (VoiceEvent) -> Unit) {
        val pcm = ByteArrayOutputStream()
        var rate = 16_000
        val outcome = withContext(io) {
            val src = source()
            rate = src.sampleRate
            try {
                src.open()
                val buf = ShortArray(rate / 10) // 100 ms
                val ep = endpointer()
                var result = Endpointer.Decision.CONTINUE
                while (isActive && g == gen) {
                    val n = src.read(buf)
                    if (n < 0) throw IllegalStateException("Mikrofon liefert keine Daten")
                    val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until n) bytes.putShort(buf[i])
                    pcm.write(bytes.array())
                    val d = ep.feed(Endpointer.rms(buf, n), 1_000 * n / rate)
                    if (d == Endpointer.Decision.SPEECH_STARTED) fromIo(VoiceEvent.Partial("…"))
                    if (d == Endpointer.Decision.END || d == Endpointer.Decision.NO_SPEECH) { result = d; break }
                    if (finishRequested) { result = if (ep.heardSpeech) Endpointer.Decision.END else Endpointer.Decision.NO_SPEECH; break }
                }
                result
            } finally {
                src.close() // the microphone is free again, whatever happened
            }
        }
        if (g != gen) return
        if (outcome != Endpointer.Decision.END) { onMain(VoiceEvent.NoSpeech); return }
        onMain(VoiceEvent.Recognizing)
        val text = transcribe(Wav.encode(pcm.toByteArray(), rate)).trim()
        onMain(if (text.isEmpty()) VoiceEvent.NoSpeech else VoiceEvent.Heard(text))
    }

    private fun failure(t: Throwable): VoiceEvent = when (t) {
        is SecurityException -> VoiceEvent.ListenFailed("Mikrofon-Erlaubnis fehlt – du kannst sie in den Android-Einstellungen erlauben.", fatal = true)
        is AuthException -> VoiceEvent.ListenFailed("Anmeldung abgelaufen – Spracherkennung nicht möglich.", fatal = false)
        is ServerUnreachableException -> VoiceEvent.ListenFailed("Server nicht erreichbar – Spracherkennung nicht möglich.", fatal = false)
        else -> VoiceEvent.ListenFailed("Das Mikrofon lässt sich gerade nicht öffnen.", fatal = false)
    }

    override fun finish() { finishRequested = true }

    override fun cancel() {
        gen++
        job?.cancel(); job = null
    }

    override fun release() = cancel()
}
