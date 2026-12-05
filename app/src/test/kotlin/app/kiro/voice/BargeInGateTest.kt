package app.kiro.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/** The barge-in decision on synthetic 20 ms frames: echo is a steady tone, the user's voice a louder one on top. */
class BargeInGateTest {
    private val t = BargeInTuning()

    /** A 20 ms frame (320 samples at 16 kHz) of a sine with the given peak amplitude, phase-continuous via [n]. */
    private fun frame(amp: Double, n: Int, hz: Double = 220.0): ShortArray = ShortArray(BargeInTuning.FRAME_SAMPLES) { i ->
        val k = n * BargeInTuning.FRAME_SAMPLES + i
        (amp * sin(2 * PI * hz * k / BargeInTuning.SAMPLE_RATE)).toInt().toShort()
    }

    /** Feeds [frames] frames of constant amplitude; returns the index (0-based, within this call) of the firing frame or -1. */
    private class Feed(val gate: BargeInGate, val f: (Double, Int) -> ShortArray) {
        var n = 0
        var fireAt = -1
        fun run(frames: Int, amp: Double): Feed {
            repeat(frames) {
                if (gate.accept(f(amp, n)) && fireAt < 0) fireAt = n
                n++
            }
            return this
        }
    }

    private fun feed(gate: BargeInGate = BargeInGate(t)) = Feed(gate) { a, n -> frame(a, n) }

    private val calibration = t.calibrationFrames // 20 frames = 400 ms

    @Test
    fun rmsOfASineIsPeakOverRootTwo() {
        assertEquals(1000.0 / Math.sqrt(2.0), BargeInGate.rms(frame(1000.0, 0)), 20.0)
        assertEquals(0.0, BargeInGate.rms(ShortArray(320)), 0.0)
        assertEquals(0.0, BargeInGate.rms(ShortArray(0)), 0.0)
    }

    @Test
    fun echoAloneNeverTriggersHoweverLoudTheSpeakerIs() {
        for (amp in listOf(300.0, 1_500.0, 4_000.0, 12_000.0)) {
            val f = feed().run(calibration, amp).run(500, amp) // 10 s of steady echo
            assertEquals("echo $amp", -1, f.fireAt)
        }
    }

    @Test
    fun echoThatPulsesLikeSpeechDoesNotTriggerEither() {
        // syllables: loud 100 ms / softer 100 ms, around 1.6x - below the 2.5x factor
        val f = feed().run(calibration, 3_000.0)
        repeat(100) { f.run(5, 4_800.0).run(5, 3_000.0) }
        assertEquals(-1, f.fireAt)
    }

    @Test
    fun theUsersVoiceOverTheEchoTriggersAfterTheRequiredStretch() {
        val f = feed().run(calibration, 3_000.0).run(10, 3_000.0)
        val voiceStart = f.n
        f.run(30, 3_000.0 + 9_000.0)
        assertTrue("fired", f.fireAt >= 0)
        val heardMs = (f.fireAt - voiceStart + 1) * t.frameMs
        assertTrue("not before ${t.minSpeechMs} ms of voice, was $heardMs", heardMs >= t.minSpeechMs)
        assertTrue("and not much later, was $heardMs", heardMs <= t.minSpeechMs + 2 * t.frameMs)
    }

    @Test
    fun theUsersVoiceOverAQuietEchoNeedsAtLeastTheAbsoluteFloor() {
        val quiet = feed().run(calibration, 100.0).run(30, 100.0)
        quiet.run(40, 1_200.0) // rms 849: below the floor of 1200
        assertEquals("below the floor", -1, quiet.fireAt)
        val talk = feed().run(calibration, 100.0).run(30, 100.0).run(40, 2_400.0) // rms 1697
        assertTrue(talk.fireAt >= 0)
    }

    @Test
    fun aShortClickDoesNotTrigger() {
        val f = feed().run(calibration, 2_000.0).run(10, 2_000.0)
        f.run(3, 20_000.0) // a 60 ms knock
        f.run(100, 2_000.0)
        assertEquals(-1, f.fireAt)
        // repeated knocks with real pauses between them (more than the tolerated gap) add up to nothing
        repeat(20) { f.run(4, 20_000.0).run(10, 2_000.0) }
        assertEquals(-1, f.fireAt)
    }

    @Test
    fun aKnockJustBelowTheStretchDoesNotTrigger() {
        val f = feed().run(calibration, 2_000.0).run(10, 2_000.0)
        f.run(t.minSpeechFrames - 1, 20_000.0)
        f.run(50, 2_000.0)
        assertEquals(-1, f.fireAt)
    }

    @Test
    fun shortGapsInsideSpeechAreTolerated() {
        val f = feed().run(calibration, 2_000.0).run(10, 2_000.0)
        // "Hal-lo": 100 ms voice, 40 ms dip, 100 ms voice, 40 ms dip, 100 ms voice
        f.run(5, 12_000.0).run(2, 2_000.0).run(5, 12_000.0).run(2, 2_000.0).run(5, 12_000.0)
        assertTrue("fired despite two 40 ms dips", f.fireAt >= 0)
    }

    @Test
    fun longGapsBreakTheStretch() {
        val f = feed().run(calibration, 2_000.0).run(10, 2_000.0)
        repeat(10) { f.run(8, 12_000.0).run(5, 2_000.0) } // 160 ms bursts with 100 ms pauses: never 280 ms in a row
        assertEquals(-1, f.fireAt)
    }

    @Test
    fun nothingCountsDuringTheCalibrationPhaseNoMatterHowLoud() {
        val f = feed().run(calibration, 25_000.0)
        assertEquals("calibration ignores even a shout", -1, f.fireAt)
    }

    @Test
    fun theCalibrationLearnsTheEchoLevelAndAnythingCloseToItDoesNotTrigger() {
        val g = BargeInGate(t)
        val f = feed(g).run(calibration, 3_000.0)
        val e = 3_000.0 / Math.sqrt(2.0)
        assertEquals("baseline close to the echo rms", e, g.baselineRms, e * 0.1)
        f.run(100, 3_000.0 * 1.5) // 3.5 dB more: still the same speaker
        assertEquals(-1, f.fireAt)
    }

    @Test
    fun theBaselineKeepsFollowingAnEchoThatGetsLouder() {
        val f = feed()
        f.run(calibration, 1_000.0)
        for (amp in listOf(1_300.0, 1_700.0, 2_200.0, 2_900.0, 3_800.0, 5_000.0, 6_500.0)) f.run(40, amp) // volume swells
        assertEquals("slowly louder echo is not a person", -1, f.fireAt)
    }

    @Test
    fun theUsersVoiceDoesNotTeachTheBaseline() {
        val g = BargeInGate(t)
        val f = feed(g).run(calibration, 2_000.0).run(20, 2_000.0)
        val before = g.baselineRms
        f.run(t.minSpeechFrames - 2, 14_000.0)
        assertEquals(before, g.baselineRms, 0.0)
    }

    @Test
    fun onceFiredItStaysFiredAndOneGateIsOnePlayback() {
        val f = feed().run(calibration, 2_000.0).run(40, 14_000.0)
        val at = f.fireAt
        assertTrue(at >= 0)
        assertTrue(f.gate.accept(frame(0.0, 0)))
        assertEquals(at, f.fireAt)
    }

    @Test
    fun partialAndEmptyFramesAreHandled() {
        val g = BargeInGate(t)
        assertFalse(g.accept(ShortArray(0)))
        assertFalse(g.accept(ShortArray(320) { 100 }, length = 10))
    }
}
