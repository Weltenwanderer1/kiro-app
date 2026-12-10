package app.kiro.voice.local

import app.kiro.voice.PcmSource
import app.kiro.voice.VoiceEvent
import app.kiro.voice.VoiceListener
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class UtteranceEndpointerTest {
    /** Feeds [pattern] (true = speech) in 64 ms chunks and returns the decisions. */
    private fun run(ep: UtteranceEndpointer, vararg parts: Pair<Boolean, Int>): List<UtteranceEndpointer.Decision> {
        val out = mutableListOf<UtteranceEndpointer.Decision>()
        for ((speech, ms) in parts) repeat(ms / 64) { out += ep.feed(speech, 64) }
        return out
    }

    @Test
    fun speechThenTheConfiguredPauseEndsTheUtterance() {
        val ep = UtteranceEndpointer(silenceMs = 800)
        val out = run(ep, false to 640, true to 2_048, false to 1_024)
        val end = out.indexOf(UtteranceEndpointer.Decision.END)
        assertTrue("ends", end >= 0)
        assertEquals("exactly one start", 1, out.count { it == UtteranceEndpointer.Decision.SPEECH_STARTED })
        val silentMs = (end + 1) * 64 - (640 + 2_048)
        assertTrue("after 800 ms of quiet, not before (was $silentMs)", silentMs in 800..864)
    }

    @Test
    fun theShorterTheSettingTheEarlierItEnds() {
        fun endAt(ms: Int): Int {
            val ep = UtteranceEndpointer(silenceMs = ms)
            val out = run(ep, true to 1_024, false to 2_048)
            return out.indexOf(UtteranceEndpointer.Decision.END) * 64
        }
        assertTrue(endAt(600) < endAt(800))
        assertTrue(endAt(800) < endAt(1_300))
        assertTrue("0.8 s is clearly faster than the old 1.5 s", endAt(1_500) - endAt(800) >= 600)
    }

    @Test
    fun aThinkingPauseShorterThanTheSettingDoesNotEnd() {
        val ep = UtteranceEndpointer(silenceMs = 800)
        val out = run(ep, true to 1_024, false to 512, true to 1_024, false to 1_024)
        assertEquals("one utterance, one start", 1, out.count { it == UtteranceEndpointer.Decision.SPEECH_STARTED })
        val end = out.indexOf(UtteranceEndpointer.Decision.END)
        assertTrue("the end comes after the second part, not in the pause", (end + 1) * 64 > 1_024 + 512 + 1_024)
    }

    @Test
    fun aClickIsNotSpeech() {
        val ep = UtteranceEndpointer(silenceMs = 800, minSpeechMs = 150)
        val out = run(ep, true to 64, false to 1_920, true to 64, false to 640)
        assertFalse(out.contains(UtteranceEndpointer.Decision.SPEECH_STARTED))
        assertFalse(ep.heardSpeech)
        assertFalse(out.contains(UtteranceEndpointer.Decision.END))
    }

    @Test
    fun silenceAloneGivesUpAfterTheNoSpeechWindow() {
        val ep = UtteranceEndpointer(noSpeechMs = 7_000)
        var last = UtteranceEndpointer.Decision.CONTINUE
        var ms = 0
        while (ms < 9_000 && last == UtteranceEndpointer.Decision.CONTINUE) { last = ep.feed(false, 64); ms += 64 }
        assertEquals(UtteranceEndpointer.Decision.NO_SPEECH, last)
        assertTrue(ms in 6_950..7_100)
    }

    @Test
    fun anEndlessMonologueIsCutAtTheCap() {
        val ep = UtteranceEndpointer(maxMs = 30_000)
        var last = UtteranceEndpointer.Decision.CONTINUE
        var ms = 0
        while (ms < 40_000 && last != UtteranceEndpointer.Decision.END) { last = ep.feed(true, 64); ms += 64 }
        assertEquals(UtteranceEndpointer.Decision.END, last)
        assertTrue(ms in 29_900..30_100)
    }

    @Test
    fun itTellsWhereTheSpeechWasForTheCut() {
        val ep = UtteranceEndpointer(silenceMs = 800)
        run(ep, false to 640, true to 1_920, false to 1_024)
        assertEquals("speech began where the run began", 640, ep.startedAtMs)
        assertEquals("speech ended at the last loud chunk", 640 + 1_920, ep.lastSpeechEndMs)
    }

    @Test
    fun theSettingIsKeptInASaneRange() {
        assertEquals(400, UtteranceEndpointer.clampSilence(10))
        assertEquals(2_500, UtteranceEndpointer.clampSilence(99_000))
        assertEquals(800, UtteranceEndpointer.clampSilence(800))
        assertEquals(800, UtteranceEndpointer.DEFAULT_SILENCE_MS)
    }

    @Test
    fun theEnergyDetectorLearnsTheRoomAndFindsSpeech() {
        val d = EnergySpeechDetector()
        val quiet = ShortArray(1_024) { (it % 7 - 3).toShort() }
        val loud = ShortArray(1_024) { if (it % 2 == 0) 6_000 else -6_000 }
        repeat(5) { assertFalse(d.isSpeech(quiet, 1_024)) }
        assertTrue(d.isSpeech(loud, 1_024))
        assertFalse(d.isSpeech(quiet, 1_024))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalListenerTest {
    /** A scripted microphone: [script] chunks of 1024 samples, loud (true) or quiet (false); quiet forever after the script. */
    private class FakeMic(val script: List<Boolean>, val failOpen: Throwable? = null) : PcmSource {
        override val sampleRate = 16_000
        var opened = false; var closed = false; var reads = 0
        override fun open() { failOpen?.let { throw it }; opened = true }
        override fun read(buf: ShortArray): Int {
            val loud = script.getOrElse(reads) { false }
            for (i in buf.indices) buf[i] = if (loud) (if (i % 2 == 0) 8_000 else -8_000).toShort() else 0
            reads++
            return buf.size
        }
        override fun close() { closed = true }
    }

    /** Loud = speech. No model needed. */
    private class AmplitudeDetector : SpeechDetector {
        override fun isSpeech(buf: ShortArray, n: Int) = buf[0].toInt() != 0
        override fun close() = Unit
    }

    private class FakeDecoder(val text: String = "Wie spät ist es?") : SpeechDecoder {
        val decoded = mutableListOf<Int>()
        var closed = false
        var failDecode = false
        override fun decode(samples: FloatArray, sampleRate: Int): String {
            if (failDecode) throw IllegalStateException("boom")
            decoded += samples.size
            return text
        }
        override fun close() { closed = true }
    }

    private fun TestScope.listener(
        mic: FakeMic, decoder: FakeDecoder? = FakeDecoder(), silence: Int = 800,
        timings: MutableList<LocalTiming> = mutableListOf(), created: MutableList<Int> = mutableListOf(),
    ): Pair<LocalListener, LocalAsr> {
        val d = StandardTestDispatcher(testScheduler)
        val asr = LocalAsr({ created += 1; decoder ?: throw IllegalStateException("model files missing") }, d)
        val l = LocalListener(backgroundScope, asr, { mic }, { AmplitudeDetector() }, { silence }, io = d, onTiming = { timings += it })
        return l to asr
    }

    private fun collect(l: VoiceListener): MutableList<VoiceEvent> = mutableListOf<VoiceEvent>().also { ev -> l.start { ev += it } }

    private val speech = List(32) { true } // 2.0 s of talking

    @Test
    fun speechThenAPauseGivesTheTranscriptAndFreesTheMicrophone() = runTest {
        val mic = FakeMic(List(6) { false } + speech + List(40) { false })
        val dec = FakeDecoder("Hallo Kiro, wie spät ist es?")
        val timings = mutableListOf<LocalTiming>()
        val (l, _) = listener(mic, dec, timings = timings)
        val ev = collect(l)
        runCurrent()

        assertEquals(listOf(VoiceEvent.Partial("…"), VoiceEvent.Recognizing, VoiceEvent.Heard("Hallo Kiro, wie spät ist es?")), ev)
        assertTrue(mic.opened); assertTrue("microphone is closed after the utterance", mic.closed)
        // reading stopped after the pause: 6 quiet + 32 loud + ~13 quiet (800 ms) chunks, not the whole script
        assertTrue("stopped at the pause, read ${mic.reads}", mic.reads in 38 + 12..38 + 14)
        // only the speech with some air around it was decoded: 2.0 s + at most 0.7 s before + 0.4 s after
        val samples = dec.decoded.single()
        assertTrue("decoded $samples samples, speech was 32768", samples in 32_768..(32_768 + 11_200 + 6_400))
        assertTrue("not the 0.8 s pause", samples < 32_768 + 12_000 + 8_000)
        assertEquals(1, timings.size)
        assertTrue(timings.single().audioMs > 2_000)
    }

    private fun readsFor(silence: Int): Int {
        var n = 0
        runTest {
            val mic = FakeMic(speech + List(60) { false })
            val (l, _) = listener(mic, silence = silence)
            collect(l); runCurrent(); n = mic.reads
        }
        return n
    }

    @Test
    fun theSettingDecidesHowLongItWaits() {
        assertTrue(readsFor(600) < readsFor(800))
        assertTrue(readsFor(800) < readsFor(1_300))
    }

    @Test
    fun noSpeechMeansNoSpeechAndNoDecoding() = runTest {
        val mic = FakeMic(emptyList())
        val dec = FakeDecoder()
        val (l, _) = listener(mic, dec)
        val ev = collect(l)
        runCurrent()
        assertEquals(listOf<VoiceEvent>(VoiceEvent.NoSpeech), ev)
        assertTrue(dec.decoded.isEmpty())
        assertTrue(mic.closed)
    }

    @Test
    fun anEmptyTranscriptIsNoSpeech() = runTest {
        val (l, _) = listener(FakeMic(speech + List(40) { false }), FakeDecoder("   "))
        val ev = collect(l)
        runCurrent()
        assertEquals(VoiceEvent.NoSpeech, ev.last())
    }

    @Test
    fun anEndlessTalkerIsCutAtTheCapAndStillTranscribed() = runTest {
        val mic = FakeMic(List(600) { true })
        val (l, _) = listener(mic)
        val ev = collect(l)
        runCurrent()
        assertTrue(ev.contains(VoiceEvent.Heard("Wie spät ist es?")))
        assertTrue("about 30 s were read, not more (${mic.reads})", mic.reads in 460..480)
    }

    @Test
    fun finishRequestedWhileTalkingEndsEarly() = runTest {
        val mic = object : PcmSource {
            override val sampleRate = 16_000
            var reads = 0
            var closed = false
            lateinit var listener: LocalListener
            override fun open() = Unit
            override fun read(buf: ShortArray): Int {
                for (i in buf.indices) buf[i] = if (i % 2 == 0) 8_000 else -8_000
                if (++reads == 20) listener.finish()
                return buf.size
            }
            override fun close() { closed = true }
        }
        val d = StandardTestDispatcher(testScheduler)
        val asr = LocalAsr({ FakeDecoder("Kurzer Satz") }, d)
        val l = LocalListener(backgroundScope, asr, { mic }, { AmplitudeDetector() }, { 800 }, io = d)
        mic.listener = l
        val ev = collect(l)
        runCurrent()
        assertEquals(VoiceEvent.Heard("Kurzer Satz"), ev.last())
        assertTrue(mic.reads in 20..22)
        assertTrue(mic.closed)
    }

    @Test
    fun cancelStopsTheMicrophoneAndSaysNothing() = runTest {
        val mic = FakeMic(List(500) { true })
        val (l, _) = listener(mic)
        val ev = collect(l)
        l.cancel()
        runCurrent()
        assertTrue("nothing was reported after the cancel: $ev", ev.none { it is VoiceEvent.Heard || it is VoiceEvent.NoSpeech })
    }

    @Test
    fun noMicrophonePermissionEndsTheConversation() = runTest {
        val (l, _) = listener(FakeMic(emptyList(), failOpen = SecurityException("no RECORD_AUDIO")))
        val ev = collect(l)
        runCurrent()
        val f = ev.single() as VoiceEvent.ListenFailed
        assertTrue(f.fatal)
        assertFalse(f.unavailable)
    }

    @Test
    fun aModelThatCannotBeLoadedIsReportedUnavailable() = runTest {
        val (l, asr) = listener(FakeMic(speech + List(40) { false }), decoder = null)
        val ev = collect(l)
        runCurrent()
        val f = ev.last() as VoiceEvent.ListenFailed
        assertTrue(f.unavailable)
        assertFalse(f.fatal)
        assertTrue(asr.loadError != null)
    }

    @Test
    fun aDecoderThatBreaksIsReportedUnavailable() = runTest {
        val dec = FakeDecoder().also { it.failDecode = true }
        val (l, _) = listener(FakeMic(speech + List(40) { false }), dec)
        val ev = collect(l)
        runCurrent()
        assertTrue((ev.last() as VoiceEvent.ListenFailed).unavailable)
    }

    @Test
    fun theModelIsLoadedOnceAndFreedOnRelease() = runTest {
        val dec = FakeDecoder()
        val created = mutableListOf<Int>()
        val mic1 = FakeMic(speech + List(40) { false })
        val (l, _) = listener(mic1, dec, created = created)
        collect(l); runCurrent()
        l.start { }; runCurrent()
        assertEquals("one load for two utterances", 1, created.size)
        assertFalse(dec.closed)
        l.release()
        runCurrent()
        assertTrue("native model freed", dec.closed)
    }

    @Test
    fun sliceCutsAcrossChunks() {
        val chunks = listOf(shortArrayOf(1, 2, 3, 4), shortArrayOf(5, 6, 7, 8), shortArrayOf(9, 10))
        assertEquals(listOf<Short>(3, 4, 5, 6, 7), LocalListener.slice(chunks, 2, 7).toList())
        assertEquals(listOf<Short>(9, 10), LocalListener.slice(chunks, 8, 99).toList())
        assertTrue(LocalListener.slice(chunks, 5, 5).isEmpty())
        assertEquals(10, LocalListener.slice(chunks, 0, 10).size)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FailoverAndChoiceTest {
    private class Recorder(val name: String, val onStart: ((VoiceEvent) -> Unit) -> Unit = {}) : VoiceListener {
        val log = mutableListOf<String>()
        override fun start(sink: (VoiceEvent) -> Unit) { log += "start"; onStart(sink) }
        override fun finish() { log += "finish" }
        override fun cancel() { log += "cancel" }
        override fun release() { log += "release" }
    }

    @Test
    fun noModelMeansAndroidAsBefore() {
        assertEquals(ListenerKind.ANDROID, ListenerChoice.choose(SpeechMode.LOCAL, localReady = false, androidAvailable = true))
        assertEquals(ListenerKind.SERVER_RECORDING, ListenerChoice.choose(SpeechMode.LOCAL, localReady = false, androidAvailable = false))
    }

    @Test
    fun aReadyModelIsTheDefaultChoice() {
        assertEquals(SpeechMode.LOCAL, SpeechMode.of(null))
        assertEquals(SpeechMode.LOCAL, SpeechMode.of("garbage"))
        assertEquals(ListenerKind.LOCAL, ListenerChoice.choose(SpeechMode.LOCAL, localReady = true, androidAvailable = true))
        assertEquals(ListenerKind.LOCAL, ListenerChoice.choose(SpeechMode.LOCAL, localReady = true, androidAvailable = false))
    }

    @Test
    fun androidAndServerAreTakenAsAsked() {
        assertEquals(ListenerKind.ANDROID, ListenerChoice.choose(SpeechMode.ANDROID, localReady = true, androidAvailable = true))
        assertEquals(ListenerKind.SERVER_RECORDING, ListenerChoice.choose(SpeechMode.ANDROID, localReady = true, androidAvailable = false))
        assertEquals(ListenerKind.SERVER_RECORDING, ListenerChoice.choose(SpeechMode.SERVER, localReady = true, androidAvailable = true))
        assertEquals(SpeechMode.SERVER, SpeechMode.of("server"))
        assertEquals(SpeechMode.ANDROID, SpeechMode.of("android"))
    }

    @Test
    fun anUnavailableModelHandsOverToTheFallbackWithoutATap() {
        val fallback = Recorder("android")
        val primary = Recorder("local") { sink -> sink(VoiceEvent.ListenFailed("x", fatal = false, unavailable = true)) }
        val l = FailoverListener(primary, { fallback })
        val ev = mutableListOf<VoiceEvent>()
        l.start { ev += it }
        assertEquals("the fallback is listening already", listOf("start"), fallback.log)
        assertTrue("the primary was stopped and freed", primary.log.containsAll(listOf("cancel", "release")))
        assertTrue(ev.single() is VoiceEvent.Notice)
        l.finish(); l.cancel()
        assertEquals(listOf("start", "finish", "cancel"), fallback.log)
        assertFalse("later calls do not reach the dead primary", primary.log.contains("finish"))
        l.release()
        assertTrue(fallback.log.contains("release"))
    }

    @Test
    fun normalEventsPassThroughAndANormalFailureDoesNotSwitch() {
        var built = 0
        val primary = Recorder("local") { sink -> sink(VoiceEvent.Heard("hallo")); sink(VoiceEvent.ListenFailed("Mikro", fatal = true)) }
        val l = FailoverListener(primary, { built++; Recorder("android") })
        val ev = mutableListOf<VoiceEvent>()
        l.start { ev += it }
        assertEquals(listOf(VoiceEvent.Heard("hallo"), VoiceEvent.ListenFailed("Mikro", fatal = true)), ev)
        assertEquals(0, built)
    }

    @Test
    fun noFallbackAtAllEndsWithAMessage() {
        val primary = Recorder("local") { sink -> sink(VoiceEvent.ListenFailed("x", fatal = false, unavailable = true)) }
        val l = FailoverListener(primary, { throw IllegalStateException("none") })
        val ev = mutableListOf<VoiceEvent>()
        l.start { ev += it }
        assertTrue((ev.single() as VoiceEvent.ListenFailed).message.isNotBlank())
        assertNull(ev.filterIsInstance<VoiceEvent.Heard>().firstOrNull())
    }
}
