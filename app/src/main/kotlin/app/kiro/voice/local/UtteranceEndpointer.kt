package app.kiro.voice.local

import app.kiro.voice.Endpointer

/** Says per chunk of microphone samples whether somebody is talking. The real one is Silero-VAD ([SherpaSpeechDetector]). */
interface SpeechDetector {
    /** Feed the next [n] samples (16 kHz mono); true while the latest audio is speech. Never throws. */
    fun isSpeech(buf: ShortArray, n: Int): Boolean
    fun close()
}

/** Plain loudness as a detector, for when the VAD model cannot be loaded: the old [Endpointer] threshold logic. */
class EnergySpeechDetector(private val minThreshold: Double = 450.0, private val calibrationMs: Int = 300, private val rate: Int = 16_000) : SpeechDetector {
    private var calibrated = 0
    private var floorSum = 0.0
    private var floorChunks = 0
    private var threshold = minThreshold

    override fun isSpeech(buf: ShortArray, n: Int): Boolean {
        val rms = Endpointer.rms(buf, n)
        if (calibrated < calibrationMs) {
            calibrated += 1_000 * n / rate
            floorSum += rms; floorChunks++
            if (calibrated >= calibrationMs) threshold = maxOf(minThreshold, floorSum / floorChunks * 2.5)
            return false
        }
        return rms > threshold
    }

    override fun close() = Unit
}

/**
 * The end-of-utterance rule on top of a per-chunk speech/no-speech decision: the pure logic of the local listener, so it is tested
 * with fake audio. An utterance starts with [minSpeechMs] of continuous speech (a click is not speech), and is over after
 * [silenceMs] without speech. [silenceMs] is the setting "Pause bis zum Senden" (700–900 ms by default, 1.5 s before 0.9).
 */
class UtteranceEndpointer(
    val silenceMs: Int = DEFAULT_SILENCE_MS,
    private val noSpeechMs: Int = 7_000,
    private val maxMs: Int = 30_000,
    private val minSpeechMs: Int = 150,
) {
    enum class Decision { CONTINUE, SPEECH_STARTED, END, NO_SPEECH }

    private var elapsed = 0
    private var run = 0 // continuous speech so far
    private var started = false
    private var silent = 0

    /** Elapsed ms at the beginning of the speech run that started the utterance (valid once started). */
    var startedAtMs = 0
        private set

    /** Elapsed ms at the end of the last chunk that was speech. */
    var lastSpeechEndMs = 0
        private set

    /** Elapsed ms of audio fed so far. */
    val elapsedMs: Int get() = elapsed

    val heardSpeech: Boolean get() = started

    fun feed(speech: Boolean, chunkMs: Int): Decision {
        elapsed += chunkMs
        var d = Decision.CONTINUE
        if (speech) {
            run += chunkMs
            silent = 0
            if (!started && run >= minSpeechMs) {
                started = true
                startedAtMs = elapsed - run
                d = Decision.SPEECH_STARTED
            }
            if (started) lastSpeechEndMs = elapsed
        } else {
            run = 0
            if (started) {
                silent += chunkMs
                if (silent >= silenceMs) return Decision.END
            }
        }
        if (!started && elapsed >= noSpeechMs) return Decision.NO_SPEECH
        if (elapsed >= maxMs) return if (started) Decision.END else Decision.NO_SPEECH
        return d
    }

    companion object {
        const val DEFAULT_SILENCE_MS = 800

        /** The choices of the setting, in ms. */
        val SILENCE_CHOICES = listOf(600, 800, 1_000, 1_300)

        fun clampSilence(ms: Int): Int = ms.coerceIn(400, 2_500)
    }
}
