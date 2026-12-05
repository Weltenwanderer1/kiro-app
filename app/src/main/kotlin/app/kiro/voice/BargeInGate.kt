package app.kiro.voice

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Every number that decides "the user is talking over Kiro" lives here, so the thresholds can be re-tuned after a
 * test on the real device without touching the logic. Levels are RMS on the 16-bit scale (0 .. 32767).
 */
data class BargeInTuning(
    /** Length of one frame the gate is fed with: 20 ms = 320 samples at 16 kHz. */
    val frameMs: Int = 20,
    /** Right after playback starts the level is only learned (the speaker's echo), never judged. */
    val calibrationMs: Int = 400,
    /** Below this level nothing counts as speech, however quiet the echo baseline is (room noise, a very good AEC). */
    val absoluteFloorRms: Double = 1_200.0,
    /** The level must reach baseline × this to count as "louder than Kiro's own echo". */
    val baselineFactor: Double = 2.5,
    /** The loud stretch must last this long in a row (gaps included) before the user is believed. */
    val minSpeechMs: Int = 280,
    /** Short dips inside the stretch (between two syllables) up to this length do not break it. */
    val maxGapMs: Int = 60,
    /** Share of loud frames within the stretch; a train of single clicks never reaches it. */
    val minLoudRatio: Double = 0.7,
    /** Baseline speed while learning (per frame): fast up, medium down. */
    val calibrationRise: Double = 0.30,
    val calibrationFall: Double = 0.10,
    /** Baseline speed afterwards: follows a louder echo quickly, forgets slowly (sentence pauses must not reset it). */
    val baselineRise: Double = 0.10,
    val baselineFall: Double = 0.005,
) {
    val calibrationFrames: Int get() = calibrationMs / frameMs
    val minSpeechFrames: Int get() = max(1, (minSpeechMs + frameMs - 1) / frameMs)
    val maxGapFrames: Int get() = maxGapMs / frameMs

    companion object {
        /** 16 kHz mono: 320 samples are 20 ms. */
        const val SAMPLE_RATE = 16_000
        const val FRAME_SAMPLES = 320
    }
}

/**
 * Decides from the microphone level whether the user talks over Kiro's reading. Pure logic: 20 ms PCM frames in,
 * "yes, interrupt" out. One gate per playback; nothing is stored apart from a few counters (no audio is kept).
 *
 * The first [BargeInTuning.calibrationMs] only teach the echo baseline. After that the level has to stay at or above
 * max(absolute floor, baseline × factor) for [BargeInTuning.minSpeechMs] in a row (short dips tolerated). Louder frames
 * never feed the baseline - the user's voice must not teach the gate that it is echo.
 */
class BargeInGate(private val t: BargeInTuning = BargeInTuning()) {
    private var frames = 0
    private var baseline = 0.0
    private var span = 0 // frames since the stretch began (loud frames and tolerated dips)
    private var loud = 0
    private var dip = 0 // quiet frames since the last loud one
    private var fired = false

    /** The echo level the gate currently assumes (exposed for tests and device tuning logs). */
    val baselineRms: Double get() = baseline

    /** Feeds one frame of 16-bit samples; true as soon as (and from then on) the user is judged to be talking. */
    fun accept(frame: ShortArray, length: Int = frame.size): Boolean = acceptLevel(rms(frame, length))

    fun acceptLevel(level: Double): Boolean {
        if (fired) return true
        frames++
        if (frames <= t.calibrationFrames) {
            baseline = when {
                frames == 1 -> level
                level > baseline -> baseline + (level - baseline) * t.calibrationRise
                else -> baseline + (level - baseline) * t.calibrationFall
            }
            return false
        }
        val threshold = max(t.absoluteFloorRms, baseline * t.baselineFactor)
        if (level >= threshold) {
            span += 1 + dip
            loud += 1
            dip = 0
            if (span >= t.minSpeechFrames && loud >= span * t.minLoudRatio) fired = true
        } else {
            // Echo (or noise) only: follow it, slowly down and a bit faster up.
            baseline += (level - baseline) * if (level > baseline) t.baselineRise else t.baselineFall
            if (span > 0) {
                dip += 1
                if (dip > t.maxGapFrames) { span = 0; loud = 0; dip = 0 }
            }
        }
        return fired
    }

    companion object {
        fun rms(frame: ShortArray, length: Int = frame.size): Double {
            val n = length.coerceIn(0, frame.size)
            if (n == 0) return 0.0
            var sum = 0.0
            for (i in 0 until n) {
                val v = frame[i].toDouble()
                sum += v * v
            }
            return sqrt(sum / n)
        }
    }
}
