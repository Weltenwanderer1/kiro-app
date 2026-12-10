package app.kiro.wake

import app.kiro.voice.PcmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sin
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private fun frame(level: Float = 0f, speech: Boolean = false, vararg hits: WakeThreshold) = ProbeFrame(level, speech, hits.toSet())

class ProbeLevelTest {
    @Test fun `silence is zero, loud speech is near one`() {
        assertEquals(0f, ProbeLevel.of(ShortArray(1600), 1600), 0f)
        val loud = ShortArray(1600) { (sin(it / 5.0) * 12000).toInt().toShort() }
        assertTrue(ProbeLevel.of(loud, 1600) > 0.8f)
        val quiet = ShortArray(1600) { (sin(it / 5.0) * 40).toInt().toShort() }
        assertTrue(ProbeLevel.of(quiet, 1600) < 0.2f)
    }

    @Test fun `only the samples that were read count, an empty read is zero`() {
        assertEquals(0f, ProbeLevel.of(ShortArray(10) { 30000 }, 0), 0f)
        assertEquals(0f, ProbeLevel.of(ShortArray(0), 5), 0f)
    }

    @Test fun `speech gate follows the room`() {
        val g = SpeechGate()
        repeat(30) { assertFalse(g.isSpeech(0.1f)) }
        assertTrue(g.isSpeech(0.7f))
        assertFalse("falls back when it is quiet again", g.isSpeech(0.1f))
    }
}

class ProbeTrackerTest {
    private fun feed(t: ProbeTracker, frames: List<ProbeFrame>): List<ProbeEvent> = frames.mapNotNull { t.onFrame(it) }

    @Test fun `a hit at all three thresholds is reported once, after the window`() {
        val t = ProbeTracker()
        val frames = List(5) { frame(0.6f, true) } + frame(0.6f, true, WakeThreshold.LOW, WakeThreshold.MEDIUM, WakeThreshold.HIGH) + List(12) { frame(0.2f, false) }
        val ev = feed(t, frames)
        assertEquals(1, ev.size)
        assertEquals(setOf(WakeThreshold.LOW, WakeThreshold.MEDIUM, WakeThreshold.HIGH), (ev.single() as ProbeEvent.Detected).at)
    }

    @Test fun `thresholds that fire a little later are merged into the same try`() {
        val t = ProbeTracker()
        val frames = listOf(frame(0.6f, true, WakeThreshold.LOW)) + List(3) { frame(0.6f, true) } + frame(0.6f, true, WakeThreshold.MEDIUM) + List(10) { frame(0.2f, false) }
        val ev = feed(t, frames)
        assertEquals(1, ev.size)
        assertEquals(setOf(WakeThreshold.LOW, WakeThreshold.MEDIUM), (ev.single() as ProbeEvent.Detected).at)
    }

    @Test fun `speech without any hit is a miss when it stops`() {
        val t = ProbeTracker()
        val ev = feed(t, List(8) { frame(0.6f, true) } + List(10) { frame(0.1f, false) })
        assertEquals(1, ev.size)
        assertEquals(800, (ev.single() as ProbeEvent.Missed).speechMs)
    }

    @Test fun `a cough or a click is no try`() {
        val t = ProbeTracker()
        assertTrue(feed(t, List(2) { frame(0.6f, true) } + List(20) { frame(0.1f, false) }).isEmpty())
    }

    @Test fun `silence is no try`() = assertTrue(feed(ProbeTracker(), List(100) { frame(0.05f, false) }).isEmpty())

    @Test fun `two tries after each other are two events`() {
        val t = ProbeTracker()
        val one = List(5) { frame(0.6f, true) } + frame(0.6f, true, WakeThreshold.LOW) + List(12) { frame(0.1f, false) }
        val two = List(8) { frame(0.6f, true) } + List(10) { frame(0.1f, false) }
        val ev = feed(t, one + two)
        assertEquals(listOf(true, false), ev.map { it is ProbeEvent.Detected })
    }

    @Test fun `endless speech ends as a miss after five seconds`() {
        val ev = feed(ProbeTracker(), List(80) { frame(0.7f, true) })
        assertEquals(1, ev.size)
        assertTrue(ev.single() is ProbeEvent.Missed)
    }
}

class ProbeSessionTest {
    private class FakeEngine(val hitAtFrame: Int, var closed: Boolean = false) : KeywordEngine {
        var n = 0
        override fun accept(pcm: ShortArray, count: Int): Boolean = ++n == hitAtFrame
        override fun close() { closed = true }
    }

    private class Boom : KeywordEngine {
        override fun accept(pcm: ShortArray, count: Int): Boolean = throw IllegalStateException("engine broke")
        override fun close() = throw IllegalStateException("close broke")
    }

    @Test fun `every threshold sees the same audio and reports itself`() {
        val low = FakeEngine(1); val high = FakeEngine(99)
        val s = ProbeSession(listOf(WakeThreshold.LOW to low, WakeThreshold.HIGH to high))
        val f = s.feed(ShortArray(1600) { 8000 }, 1600)
        assertEquals(setOf(WakeThreshold.LOW), f.hits)
        s.close()
        assertTrue(low.closed && high.closed)
    }

    @Test fun `an engine that throws is a no-hit, not a crash`() {
        val s = ProbeSession(listOf(WakeThreshold.LOW to Boom(), WakeThreshold.MEDIUM to FakeEngine(1)))
        assertEquals(setOf(WakeThreshold.MEDIUM), s.feed(ShortArray(160), 160).hits)
        s.close() // close of a broken engine does not throw either
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WakeProbeAudioTest {
    private class OneShotSource(private val frames: Int, private val fail: Boolean = false) : PcmSource {
        override val sampleRate = 16_000
        var opened = false; var closed = false; private var n = 0
        override fun open() { opened = true; if (fail) throw IllegalStateException("busy") }
        override fun read(buf: ShortArray): Int {
            if (n++ >= frames) { Thread.sleep(20); return 0 }
            buf.fill(9000); return buf.size
        }
        override fun close() { closed = true }
    }

    private class HitEngine(val at: Int) : KeywordEngine {
        var n = 0; var closed = false
        override fun accept(pcm: ShortArray, count: Int) = ++n == at
        override fun close() { closed = true }
    }

    private fun probe(src: PcmSource, engineAt: Int = 3, nullFor: WakeThreshold? = null): AudioWakeProbe =
        AudioWakeProbe(engine = { t -> if (t == nullFor) null else HitEngine(engineAt) }, source = { src }, main = { it() }, frameSamples = 160, background = { it() })

    @Test fun `a try is detected at every threshold, the microphone is closed on stop`() {
        val src = OneShotSource(40)
        val got = CountDownLatch(1)
        var event: ProbeEvent? = null
        val p = probe(src)
        p.start(onFrame = {}, onEvent = { event = it; got.countDown() }, onFailed = { error(it) })
        assertTrue("an event arrived", got.await(5, TimeUnit.SECONDS))
        assertEquals(WakeThreshold.entries.toSet(), (event as ProbeEvent.Detected).at)
        p.stop()
        assertTrue(src.closed)
    }

    @Test fun `a microphone that cannot be opened is a message`() {
        val failed = CountDownLatch(1); var msg: String? = null
        probe(OneShotSource(1, fail = true)).start({}, {}, { msg = it; failed.countDown() })
        assertTrue(failed.await(5, TimeUnit.SECONDS))
        assertTrue(msg!!.contains("Mikrofon"))
    }

    @Test fun `a missing engine is a message and the microphone never opens`() {
        val src = OneShotSource(1)
        val failed = CountDownLatch(1); var msg: String? = null
        probe(src, nullFor = WakeThreshold.HIGH).start({}, {}, { msg = it; failed.countDown() })
        assertTrue(failed.await(5, TimeUnit.SECONDS))
        assertTrue(msg!!.contains("nicht verfügbar"))
        assertFalse(src.opened)
    }

    @Test fun `stop returns at once - closing and joining are handed to the background`() {
        val src = OneShotSource(1_000_000)
        val queued = mutableListOf<() -> Unit>()
        val p = AudioWakeProbe(engine = { HitEngine(Int.MAX_VALUE) }, source = { src }, main = { it() }, frameSamples = 160, background = { queued += it })
        p.start({}, {}, { error(it) })
        val end = System.currentTimeMillis() + 5_000
        while (!src.opened && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue(src.opened)
        val t0 = System.nanoTime()
        p.stop()
        assertTrue("stop took ${(System.nanoTime() - t0) / 1_000_000} ms", (System.nanoTime() - t0) < 100_000_000L)
        assertEquals("the close/join work was handed over, not done inline", 1, queued.size)
        queued.single()()
        assertTrue(src.closed)
    }

    @Test fun `stop without start and double stop do nothing`() {
        val p = probe(OneShotSource(1)); p.stop(); p.stop()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WakeTesterTest {
    private class FakeProbe : WakeProbing {
        var starts = 0; var stops = 0
        lateinit var onFrame: (ProbeFrame) -> Unit; lateinit var onEvent: (ProbeEvent) -> Unit; lateinit var onFailed: (String) -> Unit
        override fun start(onFrame: (ProbeFrame) -> Unit, onEvent: (ProbeEvent) -> Unit, onFailed: (String) -> Unit) {
            starts++; this.onFrame = onFrame; this.onEvent = onEvent; this.onFailed = onFailed
        }
        override fun stop() { stops++ }
    }

    @Test fun `start, level, tries, stop - and the listener steps aside meanwhile`() {
        val probe = FakeProbe(); val active = mutableListOf<Boolean>()
        val t = WakeTester(probe) { active += it }
        t.start()
        assertEquals(listOf(true), active)
        probe.onFrame(frame(0.5f, true))
        assertEquals(0.5f, t.state.value.level, 0f)
        probe.onEvent(ProbeEvent.Detected(setOf(WakeThreshold.LOW, WakeThreshold.MEDIUM)))
        probe.onEvent(ProbeEvent.Missed(900))
        assertEquals(listOf(1, 2), t.state.value.attempts.map { it.number })
        assertEquals("niedrig ✓   mittel ✓   hoch ✗", t.state.value.attempts[0].summary())
        assertTrue(t.state.value.attempts[1].summary().contains("keiner Stufe"))
        t.stop()
        assertEquals(listOf(true, false), active)
        assertFalse(t.state.value.running)
        assertEquals(1, probe.stops)
    }

    @Test fun `stop when not running does nothing`() {
        val p = FakeProbe(); val t = WakeTester(p); t.stop()
        assertEquals(0, p.stops)
    }

    @Test fun `start twice is one microphone`() {
        val p = FakeProbe(); val t = WakeTester(p); t.start(); t.start()
        assertEquals(1, p.starts)
    }

    @Test fun `a failure ends the test with its message and frees the listener`() {
        val p = FakeProbe(); val active = mutableListOf<Boolean>()
        val t = WakeTester(p) { active += it }
        t.start(); p.onFailed("Das Mikrofon ist gerade nicht verfügbar.")
        assertEquals("Das Mikrofon ist gerade nicht verfügbar.", t.state.value.error)
        assertFalse(t.state.value.running)
        assertEquals(listOf(true, false), active)
    }

    @Test fun `only the last twelve tries are kept`() {
        val p = FakeProbe(); val t = WakeTester(p); t.start()
        repeat(20) { p.onEvent(ProbeEvent.Missed(500)) }
        assertEquals(12, t.state.value.attempts.size)
        assertEquals(20, t.state.value.attempts.last().number)
    }

    @Test fun `best threshold is the strictest one that recognises the most tries`() {
        fun st(vararg at: Set<WakeThreshold>) = WakeTestState(attempts = at.mapIndexed { i, a -> ProbeAttempt(i + 1, ProbeEvent.Detected(a)) })
        val all = WakeThreshold.entries.toSet()
        assertEquals(WakeThreshold.HIGH, st(all, all).bestThreshold)
        assertEquals(WakeThreshold.MEDIUM, st(all, setOf(WakeThreshold.LOW, WakeThreshold.MEDIUM)).bestThreshold)
        assertEquals(WakeThreshold.LOW, st(all, setOf(WakeThreshold.LOW)).bestThreshold)
        assertNull(WakeTestState(attempts = listOf(ProbeAttempt(1, ProbeEvent.Missed(500)))).bestThreshold)
        assertNull(WakeTestState().bestThreshold)
    }

    @Test fun `missed tries count in the total and no threshold is credited for them`() {
        val all = WakeThreshold.entries.toSet()
        val low = setOf(WakeThreshold.LOW)
        val st = WakeTestState(
            attempts = listOf(
                ProbeAttempt(1, ProbeEvent.Detected(all)), ProbeAttempt(2, ProbeEvent.Detected(low)),
                ProbeAttempt(3, ProbeEvent.Missed(700)), ProbeAttempt(4, ProbeEvent.Missed(500)),
            ),
        )
        assertEquals(4, st.total)
        assertEquals(2, st.recognizedAt(WakeThreshold.LOW))
        assertEquals(1, st.recognizedAt(WakeThreshold.MEDIUM))
        assertEquals(1, st.recognizedAt(WakeThreshold.HIGH))
        assertEquals("the one that does most, not the one that fits the detected tries only", WakeThreshold.LOW, st.bestThreshold)
    }

    @Test fun `a stricter threshold with the same count wins the tie, and missed tries never make an all`() {
        val all = WakeThreshold.entries.toSet()
        val st = WakeTestState(attempts = listOf(ProbeAttempt(1, ProbeEvent.Detected(all)), ProbeAttempt(2, ProbeEvent.Missed(600))))
        assertEquals(WakeThreshold.HIGH, st.bestThreshold)
        assertEquals(1, st.recognizedAt(WakeThreshold.HIGH))
        assertEquals(2, st.total)
        assertTrue("1 of 2 is not all", st.recognizedAt(st.bestThreshold!!) < st.total)
    }

    @Test fun `no recognised try at any threshold gives no best threshold`() {
        val st = WakeTestState(attempts = List(3) { ProbeAttempt(it + 1, ProbeEvent.Missed(500)) })
        assertNull(st.bestThreshold)
        assertEquals(3, st.total)
        assertTrue(WakeThreshold.entries.all { st.recognizedAt(it) == 0 })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WakeDiagnoseTest {
    private val ok = WakeFacts(
        enabled = true, signedIn = true, conversation = false, micAllowed = true, engineFailed = false, lastFailure = null, paused = false,
        mode = WakeMode.ALWAYS, charging = false, serviceRunning = true, appVisible = true, notificationsAllowed = true, testing = false,
    )

    private fun d(f: WakeFacts) = WakeStatusText.diagnose(f)

    @Test fun `listening`() = assertEquals(WakeWhy.LISTENING, d(ok).why)
    @Test fun `off`() = assertEquals(WakeWhy.OFF, d(ok.copy(enabled = false)).why)
    @Test fun `signed out`() = assertEquals(WakeWhy.SIGNED_OUT, d(ok.copy(signedIn = false)).why)

    @Test fun `no microphone permission leads to the app settings`() {
        val x = d(ok.copy(micAllowed = false, serviceRunning = false))
        assertEquals(WakeWhy.NO_MIC_PERMISSION, x.why); assertEquals(WakeFix.MIC_PERMISSION, x.fix)
    }

    @Test fun `waiting for the charger offers the always mode`() {
        val x = d(ok.copy(mode = WakeMode.CHARGING, charging = false, serviceRunning = false))
        assertEquals(WakeWhy.WAITING_FOR_CHARGER, x.why); assertEquals(WakeFix.ALWAYS_MODE, x.fix)
        assertTrue(x.text.contains("Ladegerät"))
        assertEquals(WakeWhy.LISTENING, d(ok.copy(mode = WakeMode.CHARGING, charging = true)).why)
    }

    @Test fun `not opened since the restart`() {
        val x = d(ok.copy(serviceRunning = false, appVisible = false))
        assertEquals(WakeWhy.NEEDS_APP_OPEN, x.why); assertTrue(x.text.contains("geöffnet"))
    }

    @Test fun `notifications off keeps the service from starting`() {
        val x = d(ok.copy(serviceRunning = false, notificationsAllowed = false))
        assertEquals(WakeWhy.NOTIFICATIONS_OFF, x.why); assertEquals(WakeFix.NOTIFICATIONS, x.fix)
    }

    @Test fun `notifications off while it listens is still said`() {
        val x = d(ok.copy(notificationsAllowed = false))
        assertEquals(WakeWhy.LISTENING, x.why); assertEquals(WakeFix.NOTIFICATIONS, x.fix)
    }

    @Test fun `engine error carries the last failure`() {
        val x = d(ok.copy(engineFailed = true, lastFailure = "Das Mikrofon ist belegt."))
        assertEquals(WakeWhy.ENGINE_ERROR, x.why); assertTrue(x.text.contains("Das Mikrofon ist belegt")); assertEquals(WakeFix.RETRY, x.fix)
    }

    @Test fun `paused, in a conversation, and testing`() {
        assertEquals(WakeFix.RESUME, d(ok.copy(paused = true)).fix)
        assertEquals(WakeWhy.CONVERSATION, d(ok.copy(conversation = true)).why)
        assertEquals(WakeWhy.TESTING, d(ok.copy(testing = true)).why)
    }

    @Test fun `the reason is never empty and the order is stable - the first true reason wins`() {
        val worst = ok.copy(enabled = true, micAllowed = false, engineFailed = true, paused = true, mode = WakeMode.CHARGING, serviceRunning = false, appVisible = false, notificationsAllowed = false)
        assertEquals(WakeWhy.NO_MIC_PERMISSION, d(worst).why)
        assertTrue(d(worst).text.isNotBlank())
    }
}

/** keywords.txt may only hold what the archive's own bpe.model produced: every piece must be a token of tokens.txt (see docs/KWS-0.6.md). */
class KeywordsFileTest {
    private val dir = File("src/main/assets/kws")
    private val tokens = File(dir, "tokens.txt").readLines().map { it.substringBefore(' ') }.toSet()
    private val lines = File(dir, "keywords.txt").readLines().filter { it.isNotBlank() }

    @Test fun `every line is pieces and the label, every piece is a known token`() {
        assertTrue(lines.size >= 8)
        for (l in lines) {
            val (pieces, label) = l.substringBeforeLast(" @").let { it to l.substringAfterLast(" @") }
            assertEquals("HEY_KIRO", label)
            val ps = pieces.split(' ').filter { it.isNotEmpty() }
            assertTrue("[$l] has pieces", ps.isNotEmpty())
            for (p in ps) assertTrue("[$p] of [$l] is a token", p in tokens)
        }
    }

    @Test fun `the spellings the spec asks for are in, without duplicates`() {
        assertEquals(lines.size, lines.toSet().size)
        for (spelling in listOf("▁HE ▁K IR O", "▁HE I ▁K IR O", "▁HA Y ▁K IR O", "▁HE Y ▁K E ER O")) {
            assertTrue("[$spelling]", lines.any { it.startsWith("$spelling @") })
        }
        assertTrue("the 0.6 spellings are still there", lines.any { it.startsWith("▁HE Y ▁K IR O @") })
    }

    @Test fun `the asset files are the ones docs KWS-0 6 pins - tokens unchanged`() {
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(File(dir, "tokens.txt").readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("fd2ded4050a55d2b1578870ba8697d02371980217806b7558bd0a5cc60f3ba53", sha)
    }
}
