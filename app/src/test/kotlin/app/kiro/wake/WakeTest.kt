package app.kiro.wake

import app.kiro.voice.Chime
import app.kiro.voice.HeyKiroNotifier
import app.kiro.voice.PcmSource
import app.kiro.voice.ServiceLink
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class FakeWakeConfig : WakeConfig {
    override var wakeEnabled = false
    override var wakeMode = WakeMode.CHARGING
    override var wakeWhenLocked = false
    override var wakeThreshold = WakeThreshold.MEDIUM
    override var wakeFalseStarts = 0
}

class WakePolicyTest {
    @Test fun `defaults are off, only while charging, not when locked, medium`() {
        val c = FakeWakeConfig()
        assertFalse(c.wakeEnabled)
        assertEquals(WakeMode.CHARGING, c.wakeMode)
        assertFalse(c.wakeWhenLocked)
        assertEquals(WakeThreshold.MEDIUM, c.wakeThreshold)
        assertEquals(WakeMode.CHARGING, WakeMode.of(null))
        assertEquals(WakeMode.CHARGING, WakeMode.of("nonsense"))
        assertEquals(WakeThreshold.MEDIUM, WakeThreshold.of("???"))
    }

    @Test fun `thresholds are ordered hoch needs more than niedrig`() {
        // The spotter's number is its acceptance threshold: a bigger one wants the word more clearly.
        assertTrue(WakeThreshold.LOW.value < WakeThreshold.MEDIUM.value && WakeThreshold.MEDIUM.value < WakeThreshold.HIGH.value)
    }

    @Test fun `listening needs the switch, a sign-in, no pause, no conversation and the charger in the charging mode`() {
        fun l(enabled: Boolean = true, signedIn: Boolean = true, mode: WakeMode = WakeMode.ALWAYS, charging: Boolean = false, paused: Boolean = false, conv: Boolean = false) =
            WakePolicy.shouldListen(enabled, signedIn, mode, charging, paused, conv)
        assertTrue(l())
        assertFalse(l(enabled = false))
        assertFalse(l(signedIn = false))
        assertFalse(l(paused = true))
        assertFalse(l(conv = true))
        assertFalse("Nur beim Laden, not charging", l(mode = WakeMode.CHARGING, charging = false))
        assertTrue("Nur beim Laden, charging", l(mode = WakeMode.CHARGING, charging = true))
    }

    @Test fun `a locked phone with the switch off only gets the hint, with it on a conversation`() {
        assertEquals(WakeAction.PromptUnlock, WakePolicy.onDetected(locked = true, whenLocked = false))
        assertEquals(WakeAction.Converse, WakePolicy.onDetected(locked = true, whenLocked = true))
        assertEquals(WakeAction.Converse, WakePolicy.onDetected(locked = false, whenLocked = false))
    }

    @Test fun `the app lock beats the switch - hint only, also on an unlocked phone and with Auch bei gesperrtem Handy on`() {
        for (locked in listOf(false, true)) for (whenLocked in listOf(false, true))
            assertEquals(WakeAction.PromptUnlock, WakePolicy.onDetected(locked, whenLocked, appLocked = true))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WakeControllerTest {
    private class FakeListening : WakeListening {
        var starts = 0; var stops = 0
        var running = false
        var onDetected: (() -> Unit)? = null
        var onFailed: ((String) -> Unit)? = null
        var thresholds = mutableListOf<WakeThreshold>()
        override fun start(threshold: WakeThreshold, onDetected: () -> Unit, onFailed: (String) -> Unit) {
            starts++; running = true; thresholds += threshold
            this.onDetected = onDetected; this.onFailed = onFailed
        }
        override fun stop() { stops++; running = false }
    }

    private class FakeService : ServiceLink {
        var asked = 0
        override var foreground = false
        override fun ensureRunning() { asked++; foreground = true }
    }

    private class FakeChime : Chime {
        val log = mutableListOf<String>()
        override fun ack() { log += "ack" }
        override fun ending() { log += "ending" }
        override fun problem() { log += "problem" }
    }

    private class FakeNotifier : HeyKiroNotifier {
        val log = mutableListOf<String>()
        override fun problem(text: String) { log += "problem:$text" }
        override fun unlockHint() { log += "unlock" }
    }

    private inner class Rig(val scope: TestScope) {
        val config = FakeWakeConfig().also { it.wakeEnabled = true }
        val listening = FakeListening()
        val service = FakeService()
        val chime = FakeChime()
        val notifier = FakeNotifier()
        var signedIn = true; var visible = true; var charging = true; var locked = false; var appLocked: () -> Boolean = { false }; var conversation = false; var mic = true
        var converseCalls = mutableListOf<Boolean>()
        var converseOk = true
        val ctl = WakeController(
            scope.backgroundScope, config, { signedIn }, { visible }, { charging }, { locked }, { appLocked() }, { conversation }, { mic },
            listening, service, chime, notifier,
            converse = { limited -> converseCalls += limited; converseOk && true.also { conversation = true } },
        )
    }

    private fun TestScope.rig() = Rig(this)

    @Test fun `off by default - nothing listens and the service is not asked for`() = runTest {
        val r = rig().also { it.config.wakeEnabled = false }
        r.ctl.refresh()
        assertEquals(WakeState.OFF, r.ctl.state.value)
        assertEquals(0, r.listening.starts)
        assertEquals(0, r.service.asked)
    }

    @Test fun `switched on while charging it asks for the service when the app is visible and listens`() = runTest {
        val r = rig()
        r.ctl.enable()
        assertEquals(1, r.service.asked)
        assertEquals(WakeState.LISTENING, r.ctl.state.value)
        assertTrue(r.listening.running)
    }

    @Test fun `nur beim Laden - no charger no microphone, plugging in starts it, unplugging stops it`() = runTest {
        val r = rig().also { it.charging = false }
        r.ctl.enable()
        assertEquals(WakeState.WAITING_FOR_CHARGER, r.ctl.state.value)
        assertFalse(r.listening.running)
        r.charging = true; r.ctl.refresh()
        assertEquals(WakeState.LISTENING, r.ctl.state.value)
        assertTrue(r.listening.running)
        r.charging = false; r.ctl.refresh()
        assertFalse(r.listening.running)
        assertEquals(WakeState.WAITING_FOR_CHARGER, r.ctl.state.value)
    }

    @Test fun `immer - listens without the charger`() = runTest {
        val r = rig().also { it.charging = false; it.config.wakeMode = WakeMode.ALWAYS }
        r.ctl.enable()
        assertEquals(WakeState.LISTENING, r.ctl.state.value)
    }

    @Test fun `from the background the service is never started - the app has to be opened once`() = runTest {
        val r = rig().also { it.visible = false }
        r.ctl.enable()
        assertEquals("no start from the background", 0, r.service.asked)
        assertFalse(r.listening.running)
        r.visible = true; r.ctl.refresh()
        assertEquals(1, r.service.asked)
        assertTrue(r.listening.running)
    }

    @Test fun `pause and resume`() = runTest {
        val r = rig(); r.ctl.enable()
        r.ctl.pause()
        assertEquals(WakeState.PAUSED, r.ctl.state.value)
        assertFalse(r.listening.running)
        r.ctl.resume()
        assertEquals(WakeState.LISTENING, r.ctl.state.value)
    }

    @Test fun `an open keyboard takes the microphone away from the listener and a closed one gives it back`() = runTest {
        val r = rig(); r.ctl.enable()
        assertTrue(r.listening.running)
        r.ctl.setKeyboardOpen(true)
        assertFalse("the keyboard's voice typing needs the microphone", r.listening.running)
        assertEquals("the state is still \"listening\", it only waits", WakeState.LISTENING, r.ctl.state.value)
        assertEquals(WakeWhy.KEYBOARD, r.ctl.diagnose(notificationsAllowed = true).why)
        r.ctl.refresh() // other changes (charger, settings) do not bring the microphone back while the keyboard is open
        assertFalse(r.listening.running)
        r.ctl.setKeyboardOpen(false)
        assertTrue("listening again", r.listening.running)
        assertEquals(2, r.listening.starts)
        assertEquals(WakeWhy.LISTENING, r.ctl.diagnose(notificationsAllowed = true).why)
    }

    @Test fun `the keyboard flag alone never starts the microphone and the same value twice changes nothing`() = runTest {
        val r = rig(); r.config.wakeEnabled = false // switched off
        r.ctl.setKeyboardOpen(true); r.ctl.setKeyboardOpen(true)
        r.ctl.setKeyboardOpen(false); r.ctl.setKeyboardOpen(false)
        assertEquals(0, r.listening.starts)
        r.ctl.enable()
        assertEquals(1, r.listening.starts)
        r.ctl.setKeyboardOpen(false)
        assertEquals("no restart for an unchanged flag", 1, r.listening.starts)
    }

    @Test fun `a keyboard flag left over when the app left the screen does not hold the microphone back`() = runTest {
        val r = rig(); r.ctl.enable()
        r.ctl.setKeyboardOpen(true)
        assertFalse(r.listening.running)
        r.visible = false; r.ctl.refresh() // the app went away with the keyboard open
        assertTrue("in the background the listener is the microphone's again", r.listening.running)
        r.visible = true; r.ctl.refresh() // and back, keyboard still counted as open
        assertFalse(r.listening.running)
    }

    @Test fun `without the microphone permission it does not listen`() = runTest {
        val r = rig().also { it.mic = false }
        r.ctl.enable()
        assertFalse(r.listening.running)
        assertEquals(WakeState.UNAVAILABLE, r.ctl.state.value)
    }

    @Test fun `signed out - it goes quiet`() = runTest {
        val r = rig(); r.ctl.enable()
        r.signedIn = false; r.ctl.refresh()
        assertEquals(WakeState.OFF, r.ctl.state.value)
        assertFalse(r.listening.running)
    }

    @Test fun `the word on an unlocked phone starts a conversation, the microphone is closed first, and listening resumes afterwards`() = runTest {
        val r = rig(); r.ctl.enable()
        r.listening.onDetected!!.invoke()
        assertEquals(listOf(false), r.converseCalls)
        assertFalse(r.listening.running)
        assertEquals(WakeState.CONVERSATION, r.ctl.state.value)
        r.conversation = false; r.ctl.refresh()
        assertFalse("not at once: our own end sound is not the word", r.listening.running)
        advanceTimeBy(WakeController.AFTER_CONVERSATION_MS + 10); runCurrent()
        assertTrue(r.listening.running)
        assertEquals(WakeState.LISTENING, r.ctl.state.value)
    }

    @Test fun `locked with the switch off - tone and unlock hint, no conversation`() = runTest {
        val r = rig().also { it.locked = true }
        r.ctl.enable()
        r.listening.onDetected!!.invoke()
        assertTrue(r.converseCalls.isEmpty())
        assertEquals(listOf("ack"), r.chime.log)
        assertEquals(listOf("unlock"), r.notifier.log)
        assertFalse("pauses for a moment so one word is not a stream of hints", r.listening.running)
        advanceTimeBy(WakeController.COOLDOWN_MS + 10); runCurrent()
        assertTrue(r.listening.running)
    }

    @Test fun `locked with the switch on - a limited conversation starts`() = runTest {
        val r = rig().also { it.locked = true; it.config.wakeWhenLocked = true }
        r.ctl.enable()
        r.listening.onDetected!!.invoke()
        assertEquals(listOf(true), r.converseCalls)
        assertTrue(r.notifier.log.isEmpty())
    }

    @Test fun `app lock active - hint only, no conversation, even with the phone unlocked and Auch bei gesperrtem Handy on`() = runTest {
        val r = rig().also { it.config.wakeWhenLocked = true; it.appLocked = { true } }
        r.ctl.enable()
        r.listening.onDetected!!.invoke()
        assertTrue(r.converseCalls.isEmpty())
        assertEquals(listOf("ack"), r.chime.log)
        assertEquals(listOf("unlock"), r.notifier.log)
        assertFalse(r.listening.running)
    }

    @Test fun `the real app lock - cold start and after the grace time in the background it is the hint, after the fingerprint a conversation`() = runTest {
        var now = 0L
        val lock = app.kiro.lock.AppLock(enabled = { true }, graceMs = 30_000, clock = { now })
        val r = rig().also { it.config.wakeWhenLocked = true; it.appLocked = lock::needsUnlock }
        r.ctl.enable()
        r.listening.onDetected!!.invoke() // cold start, locked
        assertTrue(r.converseCalls.isEmpty()); assertEquals(listOf("unlock"), r.notifier.log)
        advanceTimeBy(WakeController.COOLDOWN_MS + 10); runCurrent()
        lock.unlock() // fingerprint in the app; app goes to the background for a short time
        lock.onBackgrounded(); now += 10_000
        r.listening.onDetected!!.invoke()
        assertEquals("inside the grace time", listOf(false), r.converseCalls)
        r.conversation = false; r.ctl.refresh()
        advanceTimeBy(WakeController.AFTER_CONVERSATION_MS + 10); runCurrent()
        now += 25_000 // 35 s in the background: the flag in the lock is stale, the time counts
        r.listening.onDetected!!.invoke()
        assertEquals("no second conversation", listOf(false), r.converseCalls)
        assertEquals(listOf("unlock", "unlock"), r.notifier.log)
        advanceTimeBy(WakeController.COOLDOWN_MS + 10); runCurrent()
        lock.onForegrounded(); lock.unlock() // back in the app with the fingerprint
        r.listening.onDetected!!.invoke()
        assertEquals(listOf(false, false), r.converseCalls)
    }

    @Test fun `a failing microphone is retried a few times and then reported as not available`() = runTest {
        val r = rig(); r.ctl.enable()
        repeat(WakeController.MAX_FAILURES) {
            r.listening.onFailed!!.invoke("kaputt")
            advanceTimeBy(WakeController.RETRY_MS + 10); runCatching { runCurrent() }
        }
        assertEquals(WakeState.UNAVAILABLE, r.ctl.state.value)
        assertEquals(WakeController.MAX_FAILURES, r.listening.starts)
    }

    @Test fun `the settings change restarts the listener with the new threshold`() = runTest {
        val r = rig(); r.ctl.enable()
        r.config.wakeThreshold = WakeThreshold.HIGH
        r.ctl.settingsChanged()
        assertEquals(listOf(WakeThreshold.MEDIUM, WakeThreshold.HIGH), r.listening.thresholds)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioWakeListenerTest {
    /** A microphone made of a script: frames, then silence or an end. Never touches any file. */
    private class ScriptSource(private val frames: List<ShortArray>, private val failOpen: Boolean = false) : PcmSource {
        override val sampleRate = 16_000
        var opened = false; @Volatile var closed = false
        private var i = 0
        override fun open() { if (failOpen) error("no mic"); opened = true }
        override fun read(buffer: ShortArray): Int {
            if (closed) return -1
            if (i >= frames.size) { Thread.sleep(5); return 0 }
            val f = frames[i++]
            f.copyInto(buffer)
            return f.size
        }
        override fun close() { closed = true }
    }

    private class CountingEngine(val hitAt: Int) : KeywordEngine {
        var seen = 0; var samples = 0L; @Volatile var closed = false
        override fun accept(pcm: ShortArray, n: Int): Boolean { seen++; samples += n; return seen == hitAt }
        override fun close() { closed = true }
    }

    private fun frame(v: Short = 1) = ShortArray(1600) { v }
    private val direct: (() -> Unit) -> Unit = { it() }

    @Test fun `the word closes the microphone first and is then reported once`() {
        val src = ScriptSource(List(10) { frame() })
        val eng = CountingEngine(hitAt = 3)
        val hit = CountDownLatch(1)
        var closedWhenReported = false
        val l = AudioWakeListener({ eng }, { src }, direct)
        l.start(WakeThreshold.MEDIUM, { closedWhenReported = src.closed; hit.countDown() }, { error("no failure expected: $it") })
        assertTrue(hit.await(3, TimeUnit.SECONDS))
        assertTrue("the microphone was already closed when the main thread heard of it", closedWhenReported)
        assertEquals(3, eng.seen)
        l.stop()
        assertTrue(eng.closed)
    }

    @Test fun `without an engine it reports the problem and never opens the microphone`() {
        val src = ScriptSource(emptyList())
        val failed = CountDownLatch(1)
        AudioWakeListener({ null }, { src }, direct).start(WakeThreshold.MEDIUM, { error("no hit") }, { failed.countDown() })
        assertTrue(failed.await(3, TimeUnit.SECONDS))
        assertFalse(src.opened)
    }

    @Test fun `a microphone that cannot be opened is a report, not a crash`() {
        val failed = CountDownLatch(1)
        val eng = CountingEngine(hitAt = -1)
        AudioWakeListener({ eng }, { ScriptSource(emptyList(), failOpen = true) }, direct).start(WakeThreshold.MEDIUM, { error("no hit") }, { failed.countDown() })
        assertTrue(failed.await(3, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertTrue(eng.closed)
    }

    @Test fun `an engine that throws ends in a report and the engine and microphone are released`() {
        val src = ScriptSource(List(3) { frame() })
        val failed = CountDownLatch(1)
        val bad = object : KeywordEngine {
            override fun accept(pcm: ShortArray, n: Int): Boolean = throw IllegalStateException("native crash")
            override fun close() {}
        }
        AudioWakeListener({ bad }, { src }, direct).start(WakeThreshold.MEDIUM, { error("no hit") }, { failed.countDown() })
        assertTrue(failed.await(3, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertTrue(src.closed)
    }

    @Test fun `stop closes the microphone and the engine, a later report never arrives`() {
        val src = ScriptSource(List(1000) { frame() })
        val eng = CountingEngine(hitAt = -1)
        val l = AudioWakeListener({ eng }, { src }, direct)
        l.start(WakeThreshold.MEDIUM, { error("no hit") }, { error("no failure") })
        Thread.sleep(100)
        l.stop()
        assertTrue(src.closed)
        assertTrue(eng.closed)
        assertTrue(eng.seen > 0)
        assertNull(runCatching { l.stop() }.exceptionOrNull())
    }
}
