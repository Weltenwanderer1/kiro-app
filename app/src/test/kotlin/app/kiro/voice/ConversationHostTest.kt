package app.kiro.voice

import app.kiro.protocol.ChatScreenState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The conversation outside the screen: start, listen again, and every way it ends. Microphone, speaker, chat and system are fakes. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConversationHostTest {
    private class FakeChat : VoiceChat {
        override val state: StateFlow<ChatScreenState> = MutableStateFlow(ChatScreenState())
        val sent = mutableListOf<String>()
        override suspend fun sendVoice(text: String, interrupted: Boolean): Boolean { sent += text; return true }
        override suspend fun interrupt() {}
    }

    private class FakeListener : VoiceListener {
        var starts = 0; var cancels = 0; var releases = 0
        var sink: ((VoiceEvent) -> Unit)? = null
        override fun start(sink: (VoiceEvent) -> Unit) { starts++; this.sink = sink }
        override fun finish() {}
        override fun cancel() { cancels++ }
        override fun release() { releases++ }
        fun say(e: VoiceEvent) = sink!!(e)
    }

    private class NoSpeaker : Speaker {
        override fun open(onEvent: (SpeakerEvent) -> Unit): SpeakerSession = object : SpeakerSession {
            override fun feed(text: String) {}
            override fun end() {}
            override fun cancel() {}
        }
    }

    private class Svc : ServiceLink {
        var asked = 0
        override var foreground = true
        override fun ensureRunning() { asked++ }
    }

    private class Hold : GatewayHold {
        var held = 0; var released = 0
        override fun hold() { held++ }
        override fun release() { released++ }
    }

    private class Sounds : Chime {
        val log = mutableListOf<String>()
        override fun ack() { log += "ack" }
        override fun ending() { log += "ending" }
        override fun problem() { log += "problem" }
        override fun ready() { log += "ready" }
    }

    private class Notes : HeyKiroNotifier {
        val log = mutableListOf<String>()
        override fun problem(text: String) { log += text }
        override fun unlockHint() { log += "unlock" }
        override fun ended() { log += "ended" }
    }

    private class Focus : FocusWatch {
        var lost: (() -> Unit)? = null; var closed = 0
        override fun open(onLost: () -> Unit): AutoCloseable? { lost = onLost; return AutoCloseable { closed++ } }
    }

    private inner class Rig(val scope: TestScope) {
        val chat = FakeChat(); val listener = FakeListener(); val svc = Svc(); val hold = Hold()
        val sounds = Sounds(); val notes = Notes(); val focus = Focus()
        val opened = mutableListOf<String>(); val closed = mutableListOf<String>(); var openGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var connected = true; var mic = true; var ready = true; var falseStarts = 0; var changes = 0
        val host = ConversationHost(
            scope.backgroundScope, { ready }, { VoiceKit(listener, NoSpeaker()) }, { chat }, { connected }, { p -> opened += "$p:${if (connected) "online" else "offline"}"; openGate?.await() },
            handsFree = { true }, bargeIn = { false }, micAllowed = { mic }, service = svc, gateway = hold, chime = sounds,
            focus = focus, notifier = notes, onFalseStart = { falseStarts++ }, onChange = { changes++ }, closeLive = { closed += it },
        )
        fun begin(origin: Origin) = host.begin("default", origin).also { scope.runCurrent() }
        fun ended() = host.state.value.ended
    }

    private fun TestScope.rig() = Rig(this)

    private suspend fun TestScope.pass(ms: Long) { advanceTimeBy(ms); runCurrent() }

    @Test fun `a wake start confirms with a tone, waits for the connection, then listens and holds the gateway and the service`() = runTest {
        val r = rig()
        assertTrue(r.begin(Origin.WAKE))
        assertEquals(listOf("ack"), r.sounds.log)
        assertEquals(1, r.svc.asked)
        assertEquals(1, r.hold.held)
        assertEquals(0, r.listener.starts)
        pass(ConversationHost.GAP_MS + 10)
        assertEquals(1, r.listener.starts)
        assertTrue(r.host.active)
        assertEquals(Origin.WAKE, r.host.state.value.origin)
    }

    @Test fun `a wake start opens the live chat once the connection is there and hands it back when the conversation ends`() = runTest {
        val r = rig()
        assertTrue(r.begin(Origin.WAKE))
        assertEquals("the live chat is opened with the connection in place (the model list needs it)", listOf("default:online"), r.opened)
        assertTrue(r.closed.isEmpty())
        pass(ConversationHost.GAP_MS + 10)
        assertEquals(1, r.listener.starts)
        r.host.end(EndReason.USER); r.scope.runCurrent()
        assertEquals("ending hands the chat back, so an empty one is removed", listOf("default"), r.closed)
    }

    @Test fun `a wake start without a connection opens no live chat and has nothing to give back`() = runTest {
        val r = rig().also { it.connected = false }
        assertTrue(r.begin(Origin.WAKE))
        assertTrue(r.opened.isEmpty())
        assertEquals(EndReason.NO_CONNECTION, r.ended()?.reason)
        assertTrue(r.closed.isEmpty())
    }

    @Test fun `ending while the live chat is still being opened gives it back and never starts listening`() = runTest {
        val r = rig().also { it.openGate = kotlinx.coroutines.CompletableDeferred() }
        assertTrue(r.begin(Origin.WAKE))
        r.host.end(EndReason.USER); r.scope.runCurrent()
        r.openGate!!.complete(Unit); r.scope.runCurrent(); pass(ConversationHost.GAP_MS + 10)
        assertEquals(0, r.listener.starts)
        assertTrue("handed back (twice is harmless)", r.closed.isNotEmpty() && r.closed.all { it == "default" })
    }

    @Test fun `a conversation started in the app never touches the live chat, the screen owns that one`() = runTest {
        val r = rig()
        assertTrue(r.begin(Origin.APP)); pass(ConversationHost.GAP_MS + 10)
        r.host.end(EndReason.USER); r.scope.runCurrent()
        assertTrue(r.opened.isEmpty() && r.closed.isEmpty())
    }

    @Test fun `no second conversation, none without sign-in, none without the microphone`() = runTest {
        val r = rig()
        assertTrue(r.begin(Origin.APP))
        assertFalse(r.host.begin("default", Origin.WAKE))
        val r2 = rig().also { it.ready = false }
        assertFalse(r2.host.begin("default", Origin.WAKE))
        val r3 = rig().also { it.mic = false }
        assertFalse(r3.host.begin("default", Origin.APP))
        assertEquals(0, r3.hold.held)
    }

    @Test fun `listening - hearing - listening again - the state machine goes round`() = runTest {
        val r = rig(); r.begin(Origin.WAKE); pass(ConversationHost.GAP_MS + 10)
        assertEquals(Phase.LISTENING, r.host.state.value.ui.phase)
        r.listener.say(VoiceEvent.Heard("Wie spät ist es"))
        r.scope.runCurrent()
        assertEquals(listOf("Wie spät ist es"), r.chat.sent)
        assertEquals(Phase.THINKING, r.host.state.value.ui.phase)
    }

    @Test fun `the Beenden button ends it with a calm tone and releases everything`() = runTest {
        val r = rig(); r.begin(Origin.WAKE); pass(ConversationHost.GAP_MS + 10)
        r.host.end(EndReason.USER); r.scope.runCurrent()
        assertFalse(r.host.active)
        assertEquals(EndReason.USER, r.ended()?.reason)
        assertEquals(listOf("ack", "ready", "ending"), r.sounds.log)
        assertEquals(1, r.hold.released)
        assertEquals(1, r.focus.closed)
        assertTrue(r.listener.releases >= 1)
        assertEquals("a calm end leaves only the fixed \"Live-Gespräch beendet\" line, no problem notice", listOf("ended"), r.notes.log)
    }

    @Test fun `the speak-now tone comes once, at the first listening, not in later rounds (0_9_9)`() = runTest {
        val r = rig(); r.begin(Origin.WAKE)
        assertEquals("the keyword tone only: the microphone is not open yet", listOf("ack"), r.sounds.log)
        pass(ConversationHost.GAP_MS + 10)
        assertEquals(Phase.LISTENING, r.host.state.value.ui.phase)
        assertEquals(listOf("ack", "ready"), r.sounds.log)
        r.listener.say(VoiceEvent.Heard("Wie spät ist es")); r.scope.runCurrent()
        r.host.tap(); r.scope.runCurrent() // cut the answer off: listens again
        assertEquals("a later listening round makes no sound", listOf("ack", "ready"), r.sounds.log)
    }

    @Test fun `an app start has no speak-now tone, the screen shows it`() = runTest {
        val r = rig(); r.begin(Origin.APP)
        assertEquals(Phase.LISTENING, r.host.state.value.ui.phase)
        assertTrue(r.sounds.log.none { it == "ready" || it == "ack" })
    }

    @Test fun `the ended line is left when it ended out of sight, not when the app was on screen`() = runTest {
        val seen = rig(); seen.begin(Origin.APP); pass(ConversationHost.GAP_MS + 10)
        seen.host.end(EndReason.USER); seen.scope.runCurrent()
        assertTrue("on screen nobody needs the line", seen.notes.log.isEmpty())
        val away = rig(); away.begin(Origin.APP); away.host.setBackground(true); away.scope.runCurrent()
        away.host.end(EndReason.USER); away.scope.runCurrent()
        assertEquals(listOf("ended"), away.notes.log)
    }

    @Test fun `a problem leaves the problem notice, not the ended line`() = runTest {
        val r = rig(); r.begin(Origin.WAKE); pass(ConversationHost.GAP_MS + 10)
        r.listener.say(VoiceEvent.ListenFailed("Das Mikrofon ist belegt", fatal = true)); r.scope.runCurrent()
        assertEquals(listOf("Das Mikrofon ist belegt"), r.notes.log)
    }

    @Test fun `the spoken farewell ends it and sends nothing to the server`() = runTest {
        val r = rig(); r.begin(Origin.WAKE); pass(ConversationHost.GAP_MS + 10)
        r.listener.say(VoiceEvent.Heard("Tschüss Kiro"))
        r.scope.runCurrent()
        assertFalse(r.host.active)
        assertEquals(EndReason.USER, r.ended()?.reason)
        assertTrue(r.chat.sent.isEmpty())
    }

    @Test fun `two minutes without speech in the background end it`() = runTest {
        val r = rig(); r.begin(Origin.WAKE); pass(ConversationHost.GAP_MS + 10)
        r.host.setBackground(true); r.scope.runCurrent()
        pass(ConversationHost.IDLE_MS - 1_000)
        assertTrue(r.host.active)
        pass(2_000)
        assertFalse(r.host.active)
        assertEquals(EndReason.IDLE, r.ended()?.reason)
        assertEquals("ending", r.sounds.log.last())
    }

    @Test fun `speech restarts the two minutes`() = runTest {
        val r = rig(); r.begin(Origin.WAKE); pass(ConversationHost.GAP_MS + 10)
        r.host.setBackground(true); r.scope.runCurrent()
        pass(ConversationHost.IDLE_MS - 10_000)
        r.listener.say(VoiceEvent.Partial("hallo")); r.scope.runCurrent()
        pass(60_000)
        assertTrue("somebody is talking: no timeout", r.host.active)
    }

    @Test fun `with the app on screen there is no timeout - the old pause-by-tap rules apply`() = runTest {
        val r = rig(); r.begin(Origin.APP)
        r.host.setBackground(false)
        pass(ConversationHost.IDLE_MS * 3)
        assertTrue(r.host.active)
    }

    @Test fun `a call taking the audio ends it silently`() = runTest {
        val r = rig(); r.begin(Origin.WAKE); pass(ConversationHost.GAP_MS + 10)
        r.focus.lost!!.invoke(); r.scope.runCurrent()
        assertFalse(r.host.active)
        assertEquals(EndReason.FOCUS, r.ended()?.reason)
        assertEquals("the confirmation tone and speak-now, nothing over the call", listOf("ack", "ready"), r.sounds.log)
        assertTrue(r.notes.log.isEmpty())
    }

    @Test fun `signing out ends it`() = runTest {
        val r = rig(); r.begin(Origin.WAKE); pass(ConversationHost.GAP_MS + 10)
        r.host.end(EndReason.SIGN_OUT); r.scope.runCurrent()
        assertEquals(EndReason.SIGN_OUT, r.ended()?.reason)
        assertEquals(1, r.hold.released)
    }

    @Test fun `no connection after the wake word - problem tone, a notice, no crash`() = runTest {
        val r = rig().also { it.connected = false }
        r.begin(Origin.WAKE)
        pass(ConversationHost.CONNECT_MS + 500)
        assertFalse(r.host.active)
        assertEquals(EndReason.NO_CONNECTION, r.ended()?.reason)
        assertEquals("problem", r.sounds.log.last())
        assertEquals(listOf("Keine Verbindung zu Kiro"), r.notes.log)
        assertEquals(0, r.listener.starts)
    }

    @Test fun `a microphone or recognizer failure in the background ends it with a tone and a notice instead of waiting for a tap`() = runTest {
        val r = rig(); r.begin(Origin.WAKE); pass(ConversationHost.GAP_MS + 10)
        r.host.setBackground(true); r.scope.runCurrent()
        r.listener.say(VoiceEvent.ListenFailed("Die Spracherkennung ist gerade nicht verfügbar", fatal = true))
        r.scope.runCurrent()
        assertFalse(r.host.active)
        assertEquals(EndReason.PROBLEM, r.ended()?.reason)
        assertEquals("problem", r.sounds.log.last())
        assertEquals(1, r.notes.log.size)
        assertNotNull(r.ended()?.notice)
    }

    @Test fun `the app going to the background without a running service ends it - no microphone without the service`() = runTest {
        val r = rig(); r.begin(Origin.APP)
        r.svc.foreground = false
        r.host.setBackground(true); r.scope.runCurrent()
        assertFalse(r.host.active)
        assertEquals(EndReason.NO_BACKGROUND, r.ended()?.reason)
    }

    @Test fun `a wake conversation that nobody used counts as a Fehlstart, a used one does not`() = runTest {
        val r = rig(); r.begin(Origin.WAKE); pass(ConversationHost.GAP_MS + 10)
        r.host.setBackground(true); r.scope.runCurrent()
        pass(ConversationHost.IDLE_MS + 1_000)
        assertEquals(1, r.falseStarts)

        val u = rig(); u.begin(Origin.WAKE); u.scope.run { pass(ConversationHost.GAP_MS + 10) }
        u.listener.say(VoiceEvent.Heard("Hallo")); u.scope.runCurrent()
        u.host.end(EndReason.USER); u.scope.runCurrent()
        assertEquals(0, u.falseStarts)
    }

    @Test fun `nothing is written anywhere - the host has no file or storage dependency`() {
        // The host and the wake listener only receive callbacks and frames; this pins that the constructor takes nothing that stores audio.
        val params = ConversationHost::class.java.declaredConstructors.flatMap { it.parameterTypes.toList() }.map { it.name }
        assertTrue(params.none { it.contains("File") || it.contains("OutputStream") || it.contains("Storage") })
    }
}
