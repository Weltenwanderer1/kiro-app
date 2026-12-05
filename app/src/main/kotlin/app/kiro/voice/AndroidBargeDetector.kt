package app.kiro.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import kotlin.math.max

/**
 * Hears whether the user talks over Kiro's reading. Opens a [MediaRecorder.AudioSource.VOICE_COMMUNICATION] capture
 * (16 kHz mono; the source the system's echo cancellation is tuned for) and, if the device has them, switches
 * [AcousticEchoCanceler] and [NoiseSuppressor] on for that session. Does NOT touch the audio mode: playback keeps its
 * routing (speaker stays speaker). The frames go through a [BargeInGate] on a reader thread of their own and are
 * dropped right away - no audio is stored or sent anywhere.
 *
 * Any trouble while opening (no permission, mic busy, no effect) switches barge-in off for the rest of the session,
 * quietly: tapping to interrupt still works.
 */
class AndroidBargeDetector(
    private val tuning: BargeInTuning = BargeInTuning(),
    private val sampleRate: Int = BargeInTuning.SAMPLE_RATE,
) : BargeDetector {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var run: Run? = null
    private var dead = false // opening failed once: no barge-in for the rest of the conversation

    private class Run(val rec: AudioRecord, val aec: AcousticEchoCanceler?, val ns: NoiseSuppressor?) {
        @Volatile var active = true
        var thread: Thread? = null

        fun close() {
            active = false
            try { rec.stop() } catch (e: Throwable) { } // also wakes a blocked read()
            try { aec?.release() } catch (e: Throwable) { }
            try { ns?.release() } catch (e: Throwable) { }
            try { rec.release() } catch (e: Throwable) { }
        }
    }

    @SuppressLint("MissingPermission") // the talk mode asked for RECORD_AUDIO before it opened
    override fun start(onBargeIn: () -> Unit) {
        synchronized(lock) {
            if (dead || run != null) return
            val r = try { open() } catch (t: Throwable) { null }
            if (r == null) { dead = true; return }
            run = r
            val t = Thread({ readLoop(r, onBargeIn) }, "kiro-barge-in").apply { isDaemon = true }
            r.thread = t
            try { t.start() } catch (e: Throwable) { r.close(); run = null; dead = true }
        }
    }

    @SuppressLint("MissingPermission")
    private fun open(): Run? {
        val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, sampleRate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, max(min, sampleRate), // at least half a second of buffer (2 bytes per sample)
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            try { rec.release() } catch (e: Throwable) { }
            return null
        }
        val id = rec.audioSessionId
        val aec = try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(id)?.also { it.enabled = true } else null } catch (e: Throwable) { null }
        val ns = try { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(id)?.also { it.enabled = true } else null } catch (e: Throwable) { null }
        val run = Run(rec, aec, ns)
        try {
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { run.close(); return null }
        } catch (t: Throwable) {
            run.close()
            return null
        }
        return run
    }

    private fun readLoop(r: Run, onBargeIn: () -> Unit) {
        try {
            val gate = BargeInGate(tuning)
            val frame = ShortArray(BargeInTuning.FRAME_SAMPLES)
            var filled = 0
            while (r.active) {
                val n = r.rec.read(frame, filled, frame.size - filled)
                if (n < 0) break // device lost or closed under us
                filled += n
                if (filled < frame.size) continue
                filled = 0
                if (gate.accept(frame)) {
                    if (r.active) main.post { if (r.active) { r.active = false; onBargeIn() } }
                    break
                }
            }
        } catch (t: Throwable) {
            // never let anything leave this thread
        }
    }

    /** Closed when this returns, so the recognizer can take the microphone straight away. */
    override fun stop() {
        val r = synchronized(lock) { run.also { run = null } } ?: return
        r.close()
    }
}
