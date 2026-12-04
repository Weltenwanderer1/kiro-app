package app.kiro.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import kotlinx.coroutines.delay
import kotlin.math.max

/**
 * PCM playback through an [AudioTrack] (stream mode, 16 bit), as an assistant's speech: USAGE_ASSISTANT /
 * CONTENT_TYPE_SPEECH, with a short ducking audio focus so music gets quieter while Kiro talks.
 * Bluetooth headsets get the sound from the system routing.
 */
class AudioTrackOut(context: Context) : AudioOut {
    override var onLost: (() -> Unit)? = null

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val lock = Any()
    private var track: AudioTrack? = null
    private var focus: AudioFocusRequest? = null
    private var rate = 24_000
    private var frameBytes = 2
    private var written = 0L
    private var stopped = false

    override fun start(sampleRate: Int, channels: Int) {
        val mask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val frame = 2 * max(1, channels)
        val t = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(mask).build())
            .setBufferSizeInBytes(max(min, sampleRate * frame / 2)) // half a second of headroom
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        synchronized(lock) {
            if (stopped) { t.release(); return }
            rate = sampleRate; frameBytes = frame
            track = t
        }
        requestFocus()
        t.play()
    }

    private fun requestFocus() {
        try {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { change ->
                    // A call or another speaking app took over: stop talking. Ducking is handled by the system.
                    if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                        try { onLost?.invoke() } catch (t: Throwable) { }
                    }
                }
                .build()
            focus = req
            audioManager?.requestAudioFocus(req)
        } catch (t: Throwable) {
            // playing without focus is still better than not playing
        }
    }

    override fun write(pcm: ByteArray) {
        val t = synchronized(lock) { if (stopped) null else track } ?: return
        var off = 0
        while (off < pcm.size) {
            val n = t.write(pcm, off, pcm.size - off) // blocking: returns when queued
            if (n < 0) {
                if (synchronized(lock) { stopped }) return
                throw IllegalStateException("AudioTrack.write failed ($n)")
            }
            off += n
            written += n
        }
    }

    override suspend fun drain() {
        val t = synchronized(lock) { track } ?: return
        val totalFrames = written / frameBytes
        val deadline = System.currentTimeMillis() + 1_500 + (totalFrames * 1_000 / rate)
        while (System.currentTimeMillis() < deadline) {
            if (synchronized(lock) { stopped }) return
            val head = try { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL } catch (e: Throwable) { return }
            if (head >= totalFrames) break
            delay(40)
        }
        stop()
    }

    override fun stop() {
        val t: AudioTrack?
        val f: AudioFocusRequest?
        synchronized(lock) {
            if (stopped) return
            stopped = true
            t = track; track = null
            f = focus; focus = null
        }
        try { t?.pause(); t?.flush() } catch (e: Throwable) { }
        try { t?.release() } catch (e: Throwable) { }
        try { if (f != null) audioManager?.abandonAudioFocusRequest(f) } catch (e: Throwable) { }
    }
}

/** 16 kHz mono microphone input for the server-transcription fallback. */
class AudioRecordSource(override val sampleRate: Int = 16_000) : PcmSource {
    private var rec: AudioRecord? = null

    @SuppressLint("MissingPermission") // the caller asked for RECORD_AUDIO before opening the conversation
    override fun open() {
        val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, max(min, sampleRate * 2),
        )
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            throw IllegalStateException("AudioRecord not initialized")
        }
        rec = r
        r.startRecording()
    }

    override fun read(buf: ShortArray): Int = rec?.read(buf, 0, buf.size) ?: -1

    override fun close() {
        val r = rec ?: return
        rec = null
        try { r.stop() } catch (e: Throwable) { }
        try { r.release() } catch (e: Throwable) { }
    }
}
