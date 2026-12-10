package app.kiro.voice

import app.kiro.protocol.AuthException
import app.kiro.protocol.ServerUnreachableException
import app.kiro.protocol.SpeakConnection
import app.kiro.protocol.SpeakConnector
import app.kiro.protocol.SpeakEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class EndpointerTest {
    private fun feedAll(ep: Endpointer, vararg levels: Pair<Double, Int>): List<Endpointer.Decision> =
        levels.map { (rms, n) -> ep.feed(rms, n) }

    @Test
    fun speechThenAPauseEndsTheUtterance() {
        val ep = Endpointer()
        val out = mutableListOf<Endpointer.Decision>()
        repeat(3) { out += ep.feed(100.0, 100) } // calibrating on room noise
        out += ep.feed(3000.0, 100)
        repeat(12) { out += ep.feed(3000.0, 100) }
        repeat(13) { out += ep.feed(80.0, 100) } // 1.3 s of quiet
        assertEquals(Endpointer.Decision.SPEECH_STARTED, out[3])
        assertEquals(1, out.count { it == Endpointer.Decision.SPEECH_STARTED })
        assertEquals(Endpointer.Decision.END, out.last())
        assertTrue(out.dropLast(1).none { it == Endpointer.Decision.END })
    }

    @Test
    fun nothingButNoiseGivesUpAfterTheNoSpeechWindow() {
        val ep = Endpointer()
        var last = Endpointer.Decision.CONTINUE
        var ms = 0
        while (ms < 8_000 && last == Endpointer.Decision.CONTINUE) { last = ep.feed(120.0, 100); ms += 100 }
        assertEquals(Endpointer.Decision.NO_SPEECH, last)
        assertTrue("about 7 s", ms in 6_900..7_100)
    }

    @Test
    fun theThresholdRidesAboveLoudRooms() {
        val ep = Endpointer()
        repeat(3) { ep.feed(1_000.0, 100) } // a loud room: threshold becomes 2500
        assertEquals("room-level noise is not speech", Endpointer.Decision.CONTINUE, ep.feed(1_800.0, 100))
        assertEquals(Endpointer.Decision.SPEECH_STARTED, ep.feed(4_000.0, 100))
    }

    @Test
    fun anEndlessMonologueIsCutAtTheCap() {
        val ep = Endpointer()
        var last = Endpointer.Decision.CONTINUE
        var ms = 0
        while (ms < 40_000 && last != Endpointer.Decision.END) { last = ep.feed(if (ms < 300) 100.0 else 4_000.0, 100); if (last == Endpointer.Decision.SPEECH_STARTED) last = Endpointer.Decision.CONTINUE; ms += 100 }
        assertEquals(Endpointer.Decision.END, last)
        assertTrue(ms in 29_900..30_100)
    }

    @Test
    fun rmsOfKnownSamples() {
        assertEquals(0.0, Endpointer.rms(ShortArray(4), 4), 0.0)
        assertEquals(1000.0, Endpointer.rms(shortArrayOf(1000, -1000, 1000, -1000), 4), 0.001)
        assertEquals(0.0, Endpointer.rms(shortArrayOf(1, 2), 0), 0.0)
    }

    @Test
    fun wavHeaderIsValid() {
        val pcm = ByteArray(320) { it.toByte() }
        val wav = Wav.encode(pcm, 16_000)
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(36 + 320, b.getInt(4))
        assertEquals("WAVEfmt ", String(wav, 8, 8))
        assertEquals(1, b.getShort(20).toInt()) // PCM
        assertEquals(1, b.getShort(22).toInt()) // mono
        assertEquals(16_000, b.getInt(24))
        assertEquals(32_000, b.getInt(28))
        assertEquals(16, b.getShort(34).toInt())
        assertEquals("data", String(wav, 36, 4))
        assertEquals(320, b.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecordingListenerTest {
    /** Plays back a scripted loudness curve: one 100 ms chunk per entry, then endless silence. */
    private class ScriptedMic(private val levels: List<Short>, val failOpen: Throwable? = null, val onRead: (Int) -> Unit = {}) : PcmSource {
        override val sampleRate = 16_000
        var opened = 0; var closed = 0
        private var i = 0
        override fun open() { opened++; failOpen?.let { throw it } }
        override fun read(buf: ShortArray): Int {
            onRead(i)
            val v = levels.getOrElse(i++) { 50 }
            buf.fill(v)
            return buf.size
        }
        override fun close() { closed++ }
    }

    private val speak = List(3) { 100.toShort() } + List(15) { 3_000.toShort() } + List(14) { 60.toShort() }

    private fun TestScope.listener(mic: ScriptedMic, text: suspend (ByteArray) -> String) =
        RecordingListener(backgroundScope, text, { mic }, io = StandardTestDispatcher(testScheduler))

    @Test
    fun anUtteranceIsRecordedUploadedOnceAndHeard() = runTest {
        val mic = ScriptedMic(speak)
        val sent = mutableListOf<ByteArray>()
        val events = mutableListOf<VoiceEvent>()
        listener(mic) { wav -> sent += wav; " Wie spät ist es " }.start { events += it }
        settle()
        assertEquals(listOf(VoiceEvent.Partial("…"), VoiceEvent.Recognizing, VoiceEvent.Heard("Wie spät ist es")), events)
        assertEquals("exactly one upload", 1, sent.size)
        assertEquals("RIFF", String(sent[0], 0, 4))
        assertEquals("the microphone was opened and closed once", 1 to 1, mic.opened to mic.closed)
    }

    @Test
    fun silenceIsReportedWithoutAnyUpload() = runTest {
        val mic = ScriptedMic(emptyList())
        var uploads = 0
        val events = mutableListOf<VoiceEvent>()
        listener(mic) { uploads++; "x" }.start { events += it }
        settle()
        assertEquals(listOf<VoiceEvent>(VoiceEvent.NoSpeech), events)
        assertEquals(0, uploads)
        assertEquals(1, mic.closed)
    }

    @Test
    fun anEmptyTranscriptIsSilence() = runTest {
        val events = mutableListOf<VoiceEvent>()
        listener(ScriptedMic(speak)) { "  " }.start { events += it }
        settle()
        assertEquals(VoiceEvent.NoSpeech, events.last())
    }

    @Test
    fun cancelFreesTheMicrophoneAndSilencesTheCallbacks() = runTest {
        lateinit var l: RecordingListener
        val mic = ScriptedMic(speak, onRead = { i -> if (i == 8) l.cancel() }) // the user ends the mode mid-sentence
        val events = mutableListOf<VoiceEvent>()
        var uploads = 0
        l = listener(mic) { uploads++; "nie" }
        l.start { events += it }
        settle()
        assertEquals("microphone closed", 1, mic.closed)
        assertEquals(0, uploads)
        assertFalse("nothing is delivered after cancel", events.any { it is VoiceEvent.Heard || it is VoiceEvent.Recognizing })
    }

    @Test
    fun finishCutsTheRecordingShortButStillSendsWhatWasHeard() = runTest {
        val longTalk = List(3) { 100.toShort() } + List(200) { 3_000.toShort() }
        val events = mutableListOf<VoiceEvent>()
        val l = listener(ScriptedMic(longTalk)) { "kurz" }
        l.start { events += it }
        runCurrent()
        l.finish()
        settle()
        assertEquals(VoiceEvent.Heard("kurz"), events.last())
    }

    @Test
    fun serverTroubleBecomesAGentleMessage() = runTest {
        for ((err, fragment) in listOf(AuthException("x") to "Anmeldung", ServerUnreachableException("x") to "Server nicht erreichbar")) {
            val events = mutableListOf<VoiceEvent>()
            listener(ScriptedMic(speak)) { throw err }.start { events += it }
            settle()
            val f = events.last() as VoiceEvent.ListenFailed
            assertTrue(f.message, fragment in f.message)
            assertFalse(f.fatal)
        }
    }

    @Test
    fun noPermissionIsFatalAndTheMicrophoneStaysClosed() = runTest {
        val events = mutableListOf<VoiceEvent>()
        val mic = ScriptedMic(emptyList(), failOpen = SecurityException("no RECORD_AUDIO"))
        listener(mic) { "x" }.start { events += it }
        settle()
        val f = events.single() as VoiceEvent.ListenFailed
        assertTrue(f.fatal)
        assertEquals(1, mic.closed)
    }

    @Test
    fun aBrokenMicrophoneNeverThrowsAtTheCaller() = runTest {
        val events = mutableListOf<VoiceEvent>()
        listener(ScriptedMic(emptyList(), failOpen = IllegalStateException("kaputt"))) { "x" }.start { events += it }
        settle()
        assertTrue((events.single() as VoiceEvent.ListenFailed).let { !it.fatal })
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamingSpeakerTest {
    private class FakeConn : SpeakConnection {
        val ch = Channel<SpeakEvent>(Channel.UNLIMITED)
        override val events get() = ch
        val sent = mutableListOf<String>()
        var done = false; var stopped = false; var closed = false
        override fun sendText(text: String): Boolean { sent += text; return true }
        override fun done(): Boolean { done = true; return true }
        override fun stop() { stopped = true; ch.close() }
        override fun close() { closed = true; ch.close() }
    }

    private class FakeOut : AudioOut {
        override var onLost: (() -> Unit)? = null
        var started: Pair<Int, Int>? = null
        val written = mutableListOf<ByteArray>()
        var drained = false; var stops = 0
        var failStart: Throwable? = null
        override fun start(sampleRate: Int, channels: Int) { started = sampleRate to channels; failStart?.let { throw it } }
        override fun write(pcm: ByteArray) { written += pcm }
        override suspend fun drain() { drained = true }
        override fun stop() { stops++ }
    }

    private class Rig(scope: TestScope, val conn: FakeConn = FakeConn(), failOpen: Throwable? = null) {
        val out = FakeOut()
        val events = mutableListOf<SpeakerEvent>()
        val speaker = StreamingSpeaker(
            scope.backgroundScope, SpeakConnector { failOpen?.let { throw it }; conn }, { out },
            io = StandardTestDispatcher(scope.testScheduler),
        )
        val session = speaker.open { events += it }
    }

    @Test
    fun textGoesOutPcmComesBackAndFinishedFollowsTheDrain() = runTest {
        val r = Rig(this)
        r.session.feed("Es ist drei. ")
        r.session.feed("Wirklich. ")
        r.session.end()
        runCurrent()
        assertEquals(listOf("Es ist drei. ", "Wirklich. "), r.conn.sent)
        assertTrue(r.conn.done)

        r.conn.ch.send(SpeakEvent.Start(24_000, 1))
        r.conn.ch.send(SpeakEvent.Audio(byteArrayOf(1, 2, 3, 4)))
        r.conn.ch.send(SpeakEvent.Audio(byteArrayOf(5, 6)))
        runCurrent()
        assertEquals(24_000 to 1, r.out.started)
        assertEquals(listOf(SpeakerEvent.Started), r.events)
        assertEquals(2, r.out.written.size)

        r.conn.ch.send(SpeakEvent.End)
        settle()
        assertTrue(r.out.drained)
        assertEquals(listOf(SpeakerEvent.Started, SpeakerEvent.Finished), r.events)
        assertTrue("socket and track released", r.conn.closed && r.out.stops >= 1)
    }

    @Test
    fun cancelStopsTheServerAndTheSpeakerAndReportsNothing() = runTest {
        val r = Rig(this)
        r.session.feed("Ein langer Satz. ")
        runCurrent()
        r.conn.ch.send(SpeakEvent.Start(24_000, 1))
        r.conn.ch.send(SpeakEvent.Audio(byteArrayOf(1, 2)))
        runCurrent()
        r.session.cancel()
        settle()
        assertTrue(r.conn.stopped)
        assertTrue(r.out.stops >= 1)
        assertEquals("only the start, nothing after the cancel", listOf<SpeakerEvent>(SpeakerEvent.Started), r.events)
        r.session.feed("zu spät")
        assertEquals(listOf("Ein langer Satz. "), r.conn.sent)
    }

    @Test
    fun aBrokenSocketMidwayReportsFailureOnce() = runTest {
        val r = Rig(this)
        r.session.feed("Hallo. ")
        runCurrent()
        r.conn.ch.send(SpeakEvent.Start(24_000, 1))
        r.conn.ch.send(SpeakEvent.Failed(app.kiro.protocol.ConnectionLostException("weg")))
        settle()
        assertEquals(1, r.events.count { it is SpeakerEvent.Failed })
        assertTrue(r.events.none { it == SpeakerEvent.Finished })
    }

    @Test
    fun fallbackFromTheServerIsAFriendlyFailure() = runTest {
        val r = Rig(this)
        r.session.feed("Hallo. ")
        r.conn.ch.send(SpeakEvent.Fallback)
        settle()
        assertTrue((r.events.single() as SpeakerEvent.Failed).message.contains("Vorlesen"))
    }

    @Test
    fun aSocketThatCannotBeOpenedFailsGentlyAndNeverThrows() = runTest {
        val r = Rig(this, failOpen = AuthException("abgelaufen"))
        r.session.feed("Hallo. ")
        settle()
        val f = r.events.single() as SpeakerEvent.Failed
        assertTrue(f.message, "Anmeldung" in f.message)
        val r2 = Rig(this, failOpen = IllegalStateException("kaputt"))
        r2.session.feed("Hallo. ")
        settle()
        assertTrue(r2.events.single() is SpeakerEvent.Failed)
    }

    @Test
    fun aTrackThatFailsToStartIsStillReleased() = runTest {
        val r = Rig(this)
        r.out.failStart = IllegalStateException("play() kaputt")
        r.session.feed("Hallo. ")
        runCurrent()
        r.conn.ch.send(SpeakEvent.Start(24_000, 1))
        settle()
        assertTrue(r.events.single() is SpeakerEvent.Failed)
        assertTrue("track and audio focus released", r.out.stops >= 1)
    }

    @Test
    fun theSystemTakingTheAudioAwayStopsTheSpeech() = runTest {
        val r = Rig(this)
        r.session.feed("Hallo. ")
        runCurrent()
        r.conn.ch.send(SpeakEvent.Start(24_000, 1))
        r.conn.ch.send(SpeakEvent.Audio(byteArrayOf(1, 2)))
        runCurrent()
        r.out.onLost!!.invoke() // e.g. an incoming call
        settle()
        assertTrue(r.events.last() is SpeakerEvent.Failed)
        assertTrue(r.conn.stopped)
    }

    // --- warming the socket up during the wait for the answer ---

    private class CountingConnector(val conns: MutableList<FakeConn> = mutableListOf()) : SpeakConnector {
        var opens = 0
        override suspend fun open(): SpeakConnection { opens++; return FakeConn().also { conns += it } }
    }

    private fun speakerOn(scope: TestScope, c: SpeakConnector, out: FakeOut = FakeOut()) =
        StreamingSpeaker(scope.backgroundScope, c, { out }, io = StandardTestDispatcher(scope.testScheduler))

    @Test
    fun aWarmedSocketIsUsedByTheNextReplyInsteadOfDialingAgain() = runTest {
        val c = CountingConnector()
        val sp = speakerOn(this, c)
        sp.warmUp(); runCurrent()
        assertEquals("dialled ahead of the first sentence", 1, c.opens)

        val session = sp.open { }
        session.feed("Hallo. "); session.end(); runCurrent()
        assertEquals("no second dial", 1, c.opens)
        assertEquals(listOf("Hallo. "), c.conns.single().sent)
        assertFalse("the warmed socket is not closed under the reply", c.conns.single().closed)
    }

    @Test
    fun warmingTwiceStillDialsOnce() = runTest {
        val c = CountingConnector()
        val sp = speakerOn(this, c)
        sp.warmUp(); sp.warmUp(); runCurrent()
        assertEquals(1, c.opens)
    }

    @Test
    fun anUnusedWarmSocketIsClosedAfterTheTtl() = runTest {
        val c = CountingConnector()
        val sp = speakerOn(this, c)
        sp.warmUp(); runCurrent()
        testScheduler.advanceTimeBy(StreamingSpeaker.WARM_TTL_MS - 1); runCurrent()
        assertFalse(c.conns.single().closed)
        testScheduler.advanceTimeBy(2); runCurrent()
        assertTrue("nobody spoke: the socket is released", c.conns.single().closed)
        // a reply afterwards starts cold and works
        val session = sp.open { }
        session.feed("Später. "); runCurrent()
        assertEquals(2, c.opens)
        assertEquals(listOf("Später. "), c.conns.last().sent)
    }

    @Test
    fun aReplyTakingTheWarmSocketIsNotKilledByTheTtl() = runTest {
        val c = CountingConnector()
        val sp = speakerOn(this, c)
        sp.warmUp(); runCurrent()
        val session = sp.open { }
        session.feed("Lang. "); runCurrent()
        testScheduler.advanceTimeBy(StreamingSpeaker.WARM_TTL_MS * 2); runCurrent()
        assertFalse("a reply in progress keeps its socket", c.conns.single().closed)
    }

    @Test
    fun aFailedWarmUpIsJustAColdStart() = runTest {
        var n = 0
        val good = FakeConn()
        val sp = speakerOn(this, SpeakConnector { if (n++ == 0) throw app.kiro.protocol.ServerUnreachableException("down") else good })
        sp.warmUp(); runCurrent()
        val events = mutableListOf<SpeakerEvent>()
        val session = sp.open { events += it }
        session.feed("Hallo. "); runCurrent()
        assertEquals(listOf("Hallo. "), good.sent)
        assertTrue(events.none { it is SpeakerEvent.Failed })
    }
}

/** All work here lives in `backgroundScope`, which `advanceUntilIdle` ignores; run what is due, a few times over. */
private fun TestScope.settle() = repeat(10) { runCurrent() }
