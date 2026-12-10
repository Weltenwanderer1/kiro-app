package app.kiro.voice

import app.kiro.protocol.verbatim
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.ChatState
import app.kiro.protocol.SendState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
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

/** The talk mode wired to fakes: microphone, speaker and chat are scripted, the machine and the runner are real. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceConversationTest {

    private class FakeChat : VoiceChat {
        val st = MutableStateFlow(ChatScreenState(chat = ChatState(items = listOf(ChatItem.Assistant("h:a:1", "Alte Antwort.", streaming = false)))))
        override val state: StateFlow<ChatScreenState> = st
        val sent = mutableListOf<Pair<String, Boolean>>()
        var interrupts = 0
        var accept = true
        private var n = 0

        override suspend fun sendVoice(text: String, interrupted: Boolean): Boolean {
            sent += text to interrupted
            val id = "l:${++n}"
            st.update { it.copy(chat = it.chat.copy(items = it.chat.items + ChatItem.User(id, text, sendState = if (accept) SendState.SENT else SendState.FAILED, error = if (accept) null else verbatim("Keine Verbindung – Senden fehlgeschlagen")))) }
            return accept
        }

        override suspend fun interrupt() { interrupts++ }

        fun running(b: Boolean) = st.update { it.copy(chat = it.chat.copy(running = b)) }

        /** Sets (or grows) the answer bubble [id]. */
        fun answer(id: String, text: String, streaming: Boolean = true) = st.update { s ->
            val items = s.chat.items.toMutableList()
            val i = items.indexOfFirst { it.id == id }
            val bubble = ChatItem.Assistant(id, text, streaming)
            if (i >= 0) items[i] = bubble else items += bubble
            s.copy(chat = s.chat.copy(items = items, running = true))
        }

        fun finish(id: String? = null) {
            st.update { s -> s.copy(chat = s.chat.copy(items = s.chat.items.map { if (it is ChatItem.Assistant && (id == null || it.id == id)) it.copy(streaming = false) else it }, running = false)) }
        }
    }

    /** Everything the two microphones do, in order: "watch+", "watch-", "listen". */
    private val log = mutableListOf<String>()

    private inner class FakeDetector : BargeDetector {
        var starts = 0; var stops = 0
        var failOnStart: Throwable? = null
        var failOnStop: Throwable? = null
        private var cb: (() -> Unit)? = null
        override fun start(onBargeIn: () -> Unit) { starts++; log += "watch+"; failOnStart?.let { throw it }; cb = onBargeIn }
        override fun stop() { stops++; log += "watch-"; failOnStop?.let { throw it } }
        fun hear() = cb!!.invoke()
    }

    private inner class FakeListener : VoiceListener {
        var starts = 0; var finishes = 0; var cancels = 0; var releases = 0
        var failOnStart: Throwable? = null
        private var sink: ((VoiceEvent) -> Unit)? = null
        override fun start(sink: (VoiceEvent) -> Unit) { starts++; log += "listen"; failOnStart?.let { throw it }; this.sink = sink }
        override fun finish() { finishes++ }
        override fun cancel() { cancels++ }
        override fun release() { releases++ }
        fun say(e: VoiceEvent) = sink!!(e)
    }

    private class FakeSession(val emit: (SpeakerEvent) -> Unit) : SpeakerSession {
        val fed = StringBuilder()
        var ended = false; var cancelled = false
        override fun feed(text: String) { fed.append(text) }
        override fun end() { ended = true }
        override fun cancel() { cancelled = true }
    }

    private class FakeSpeaker : Speaker {
        val sessions = mutableListOf<FakeSession>()
        var warmUps = 0
        override fun warmUp() { warmUps++ }
        override fun open(onEvent: (SpeakerEvent) -> Unit): SpeakerSession = FakeSession(onEvent).also { sessions += it }
    }

    private inner class Rig(scope: TestScope, handsFree: Boolean = true, bargeIn: Boolean = true, latency: VoiceLatencyLog? = null) {
        val chat = FakeChat()
        val listener = FakeListener()
        val speaker = FakeSpeaker()
        val detector = FakeDetector()
        var ended = 0
        val conv = VoiceConversation(
            scope.backgroundScope, chat, listener, speaker, handsFree, bargeIn, detector, onEnded = { ended++ },
            latency = latency, clock = { scope.testScheduler.currentTime },
        )
        val phase get() = conv.ui.value.phase
        init { conv.start(); scope.runCurrent() }
    }

    private fun TestScope.rig(handsFree: Boolean = true, bargeIn: Boolean = true, latency: VoiceLatencyLog? = null) = Rig(this, handsFree, bargeIn, latency)

    @Test
    fun theHandsFreeRoundTripListensSendsSpeaksAndListensAgain() = runTest {
        val r = rig()
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(1, r.listener.starts)

        r.listener.say(VoiceEvent.Partial("wie spät"))
        r.listener.say(VoiceEvent.Heard("Wie spät ist es?"))
        runCurrent()
        assertEquals(Phase.THINKING, r.phase)
        assertEquals(listOf("Wie spät ist es?" to false), r.chat.sent)
        assertTrue("nothing to say yet", r.speaker.sessions.isEmpty())

        // the answer streams in; the first sentence is spoken before the answer is over
        r.chat.answer("a:1", "Es ist ")
        runCurrent()
        assertTrue(r.speaker.sessions.isEmpty())
        r.chat.answer("a:1", "Es ist kurz nach drei. Ich schaue noch ")
        runCurrent()
        val s = r.speaker.sessions.single()
        assertEquals("Es ist kurz nach drei. ", s.fed.toString())
        assertFalse(s.ended)

        s.emit(SpeakerEvent.Started)
        runCurrent()
        assertEquals(Phase.SPEAKING, r.phase)

        r.chat.answer("a:1", "Es ist kurz nach drei. Ich schaue noch nach.\n```\ncode()\n```\n")
        r.chat.finish()
        runCurrent()
        assertTrue(s.ended)
        assertFalse("the code block is never spoken", s.fed.toString().contains("code()"))
        assertTrue(s.fed.toString(), s.fed.toString().contains("Ich schaue noch"))
        assertEquals("still playing: no listening yet", Phase.SPEAKING, r.phase)

        s.emit(SpeakerEvent.Finished)
        runCurrent()
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(2, r.listener.starts)
        assertEquals("the old answer from before the turn was not read", 1, r.speaker.sessions.size)
    }

    @Test
    fun tappingWhileSpeakingStopsEverythingAndTheNextTurnSaysInterrupted() = runTest {
        val r = rig()
        r.listener.say(VoiceEvent.Heard("Erzähl mir etwas"))
        runCurrent()
        r.chat.answer("a:1", "Es war einmal ein Drache. Der wohnte in einer Höhle. ")
        runCurrent()
        val s = r.speaker.sessions.single()
        s.emit(SpeakerEvent.Started)
        runCurrent()
        assertEquals(Phase.SPEAKING, r.phase)

        r.conv.tap()
        runCurrent()
        assertTrue(s.cancelled)
        assertEquals("the server turn is stopped like the stop button does", 1, r.chat.interrupts)
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(2, r.listener.starts)

        // late callbacks and late text of the cut-off turn change nothing
        s.emit(SpeakerEvent.Finished)
        r.chat.answer("a:1", "Es war einmal ein Drache. Der wohnte in einer Höhle. Und weiter geht es. ")
        r.chat.finish()
        runCurrent()
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(1, r.speaker.sessions.size)

        r.listener.say(VoiceEvent.Heard("Stopp, anderes Thema"))
        runCurrent()
        assertEquals(listOf("Erzähl mir etwas" to false, "Stopp, anderes Thema" to true), r.chat.sent)
    }

    @Test
    fun aFailedSendPausesWithAMessageAndSpeaksNothing() = runTest {
        val r = rig()
        r.chat.accept = false
        r.listener.say(VoiceEvent.Heard("Hallo"))
        runCurrent()
        assertEquals(Phase.PAUSED, r.phase)
        assertEquals("Keine Verbindung – Senden fehlgeschlagen", r.conv.ui.value.notice)
        assertTrue(r.speaker.sessions.isEmpty())
        assertEquals("the microphone is not left open", 0, r.listener.finishes)
        assertEquals(1, r.listener.starts)
    }

    @Test
    fun endingFreesTheMicrophoneAndStopsSpeechButLeavesTheServerTurnRunning() = runTest {
        val r = rig()
        r.listener.say(VoiceEvent.Heard("Mach etwas Langes"))
        runCurrent()
        r.chat.answer("a:1", "Ich fange an. Das dauert. ")
        runCurrent()
        val s = r.speaker.sessions.single()
        s.emit(SpeakerEvent.Started)
        runCurrent()

        r.conv.end()
        runCurrent()
        assertEquals(Phase.ENDED, r.phase)
        assertTrue(s.cancelled)
        assertEquals(1, r.listener.releases)
        assertTrue(r.listener.cancels >= 1)
        assertEquals(0, r.chat.interrupts)
        assertEquals(1, r.ended)

        r.conv.end(); r.conv.tap(); r.listener.say(VoiceEvent.Heard("hallo"))
        runCurrent()
        assertEquals("ending twice releases once", 1, r.listener.releases)
        assertEquals(1, r.ended)
        assertEquals(1, r.chat.sent.size)
    }

    @Test
    fun aBrokenSpeakerKeepsTheTextAndTheConversationGoing() = runTest {
        val r = rig()
        r.listener.say(VoiceEvent.Heard("Hallo"))
        runCurrent()
        r.chat.answer("a:1", "Guten Tag. Wie geht es dir? ")
        runCurrent()
        val s = r.speaker.sessions.single()
        s.emit(SpeakerEvent.Failed("Vorlesen ist gerade nicht möglich"))
        runCurrent()
        r.chat.answer("a:1", "Guten Tag. Wie geht es dir? Mir geht es gut. ")
        r.chat.finish()
        runCurrent()
        assertEquals("nothing more is fed to a dead speaker", "Guten Tag. Wie geht es dir? ", s.fed.toString())
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals("Vorlesen ist gerade nicht möglich", r.conv.ui.value.notice)
        assertEquals(2, r.listener.starts)
    }

    @Test
    fun anAnswerWithNothingToSayNeverOpensTheSpeaker() = runTest {
        val r = rig()
        r.listener.say(VoiceEvent.Heard("Mach das"))
        runCurrent()
        r.chat.running(true)
        r.chat.answer("a:1", "```\nnur code\n```\nMEDIA:/x/y.png\n")
        r.chat.finish()
        runCurrent()
        assertTrue(r.speaker.sessions.isEmpty())
        assertEquals(Phase.LISTENING, r.phase)
    }

    @Test
    fun anAnswerThatNeverStartsGivesUpWithAMessage() = runTest {
        val r = rig()
        r.listener.say(VoiceEvent.Heard("Hallo"))
        runCurrent()
        assertEquals(Phase.THINKING, r.phase)
        advanceTimeBy(26_000)
        runCurrent()
        assertEquals(Phase.PAUSED, r.phase)
        assertEquals("Keine Antwort erhalten", r.conv.ui.value.notice)
    }

    @Test
    fun aListChangedUnderUsByAResyncDoesNotReadTheOldHistoryAloud() = runTest {
        val r = rig()
        r.listener.say(VoiceEvent.Heard("Hallo"))
        runCurrent()
        r.chat.running(true)
        runCurrent()
        // reconnect: the timeline is rebuilt from the transcript with other ids, long history included
        r.chat.st.update {
            it.copy(chat = it.chat.copy(items = listOf(
                ChatItem.Assistant("h:a:10", "Uralte Antwort eins. Uralte Antwort zwei. ", streaming = false),
                ChatItem.User("h:u:11", "Hallo"),
                ChatItem.Assistant("h:a:12", "Die echte Antwort. ", streaming = false),
            )))
        }
        r.chat.running(false)
        runCurrent()
        assertTrue("history is never read out", r.speaker.sessions.isEmpty())
        assertEquals(Phase.LISTENING, r.phase)
    }

    @Test
    fun aMicrophoneThatCannotStartPausesWithAMessageInsteadOfCrashing() = runTest {
        val l = FakeListener().apply { failOnStart = IllegalStateException("kein Mikro") }
        val conv = VoiceConversation(backgroundScope, FakeChat(), l, FakeSpeaker())
        conv.start()
        runCurrent()
        assertEquals(Phase.PAUSED, conv.ui.value.phase)
        assertNotNull(conv.ui.value.notice)
    }

    @Test
    fun withoutHandsFreeTheMicrophoneStaysClosedAfterTheAnswer() = runTest {
        val r = rig(handsFree = false)
        r.listener.say(VoiceEvent.Heard("Hallo"))
        runCurrent()
        r.chat.answer("a:1", "Hallo Alex. ")
        r.chat.finish()
        runCurrent()
        val s = r.speaker.sessions.single()
        s.emit(SpeakerEvent.Started); s.emit(SpeakerEvent.Finished)
        runCurrent()
        assertEquals(Phase.PAUSED, r.phase)
        assertEquals(1, r.listener.starts)
        r.conv.tap()
        runCurrent()
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(2, r.listener.starts)
    }

    @Test
    fun severalAnswerBubblesAfterAToolRoundAreAllSpoken() = runTest {
        val r = rig()
        r.listener.say(VoiceEvent.Heard("Such mir das raus"))
        runCurrent()
        r.chat.answer("a:1", "Ich schaue nach", streaming = false)
        runCurrent()
        r.chat.answer("a:2", "Gefunden. Es sind drei Treffer.", streaming = true)
        r.chat.finish()
        runCurrent()
        val s = r.speaker.sessions.single()
        assertTrue(s.fed.toString(), s.fed.toString().contains("Ich schaue nach."))
        assertTrue(s.fed.toString(), s.fed.toString().contains("Gefunden. Es sind drei Treffer."))
        assertNull(r.conv.ui.value.notice)
    }

    // ---- barge-in -----------------------------------------------------------------------------------------------------------

    /** Hands-free round to the point where Kiro is reading. */
    private fun TestScope.speakingRig(handsFree: Boolean = true, bargeIn: Boolean = true): Pair<Rig, FakeSession> {
        val r = rig(handsFree, bargeIn)
        r.listener.say(VoiceEvent.Heard("Erzähl mir etwas"))
        runCurrent()
        r.chat.answer("a:1", "Es war einmal ein Drache. Der wohnte in einer Höhle. ")
        runCurrent()
        val s = r.speaker.sessions.single()
        s.emit(SpeakerEvent.Started)
        runCurrent()
        assertEquals(Phase.SPEAKING, r.phase)
        return r to s
    }

    @Test
    fun talkingOverTheReadingCutsItAndClosesTheDetectorBeforeTheRecognizerOpens() = runTest {
        val (r, s) = speakingRig()
        assertEquals(1, r.detector.starts)
        assertEquals(listOf("listen", "watch+"), log)
        log.clear()

        r.detector.hear()
        runCurrent()
        assertTrue(s.cancelled)
        assertEquals("the server turn is stopped like the stop button does", 1, r.chat.interrupts)
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(listOf("watch-", "listen"), log)

        r.listener.say(VoiceEvent.Heard("Stopp, anderes Thema"))
        runCurrent()
        assertEquals(listOf("Erzähl mir etwas" to false, "Stopp, anderes Thema" to true), r.chat.sent)
    }

    @Test
    fun aBargeInListensEvenWhenHandsFreeIsOff() = runTest {
        val (r, s) = speakingRig(handsFree = false)
        r.detector.hear()
        runCurrent()
        assertTrue(s.cancelled)
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(2, r.listener.starts)
    }

    @Test
    fun theWatchStopsWhenTheAnswerEndsAndTheDetectorIsNotHeardAnyMore() = runTest {
        val (r, s) = speakingRig()
        r.chat.finish()
        runCurrent()
        s.emit(SpeakerEvent.Finished)
        runCurrent()
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(1, r.detector.stops)
        assertEquals("watch closes before the recognizer opens", listOf("listen", "watch+", "watch-", "listen"), log)
        val listens = r.listener.starts
        r.detector.hear() // a late callback of the closed watch
        runCurrent()
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(listens, r.listener.starts)
        assertEquals(0, r.chat.interrupts)
    }

    @Test
    fun tappingStopsTheWatchToo() = runTest {
        val (r, _) = speakingRig()
        r.conv.tap()
        runCurrent()
        assertEquals(1, r.detector.stops)
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(listOf("listen", "watch+", "watch-", "listen"), log)
    }

    @Test
    fun endingWhileSpeakingReleasesTheDetectorMicrophoneBeforeEverythingElse() = runTest {
        val (r, s) = speakingRig()
        r.conv.end()
        runCurrent()
        assertEquals(Phase.ENDED, r.phase)
        assertTrue(r.detector.stops >= 1)
        assertEquals(1, r.listener.releases)
        assertTrue(s.cancelled)
        assertEquals("watch-", log.last { it.startsWith("watch") })
        r.detector.hear() // too late: nothing revives the mode
        runCurrent()
        assertEquals(Phase.ENDED, r.phase)
        assertEquals(0, r.chat.interrupts)
    }

    @Test
    fun aDetectorThatCannotStartOrStopDoesNotBreakTheConversation() = runTest {
        val r = rig()
        r.detector.failOnStart = IllegalStateException("mic busy")
        r.detector.failOnStop = IllegalStateException("gone")
        r.listener.say(VoiceEvent.Heard("Hallo"))
        runCurrent()
        r.chat.answer("a:1", "Guten Tag. Wie geht es dir? ")
        runCurrent()
        r.speaker.sessions.single().emit(SpeakerEvent.Started)
        runCurrent()
        assertEquals(Phase.SPEAKING, r.phase)
        r.chat.finish()
        runCurrent()
        r.speaker.sessions.single().emit(SpeakerEvent.Finished)
        runCurrent()
        assertEquals(Phase.LISTENING, r.phase)
        assertNull("no error shown for a missing detector", r.conv.ui.value.notice)
        r.conv.end()
        runCurrent()
        assertEquals(Phase.ENDED, r.phase)
        assertEquals(1, r.listener.releases)
    }

    @Test
    fun withBargeInSwitchedOffTheDetectorIsNeverOpened() = runTest {
        val (r, _) = speakingRig(bargeIn = false)
        assertEquals(0, r.detector.starts)
        r.conv.setBargeIn(true) // switched on mid-sentence: starts watching
        runCurrent()
        assertEquals(1, r.detector.starts)
        r.conv.setBargeIn(false)
        runCurrent()
        assertEquals(1, r.detector.stops)
    }

    @Test
    fun everyStageOfASpokenTurnIsTimed() = runTest {
        val log = VoiceLatencyLog()
        val r = rig(latency = log)
        r.listener.say(VoiceEvent.Partial("…"))
        advanceTimeBy(1_000)
        r.listener.say(VoiceEvent.Recognizing)          // end of speech
        advanceTimeBy(300)
        r.listener.say(VoiceEvent.Heard("Wie spät ist es?")) // transcript: 300 ms later
        runCurrent()
        assertEquals(Phase.THINKING, r.phase)
        advanceTimeBy(500)
        r.chat.answer("a:1", "Es ist kurz nach drei. Mehr dazu gleich.") // first text 500 ms after the send
        runCurrent()
        val s = r.speaker.sessions.single()
        advanceTimeBy(200)
        s.emit(SpeakerEvent.Started)                    // first sound
        runCurrent()
        r.chat.finish()
        runCurrent()
        s.emit(SpeakerEvent.Finished)
        runCurrent()

        val line = log.lines.value.single()
        assertTrue(line, line.contains("Erkennen 300 ms"))
        assertTrue(line, line.contains("Senden 0 ms"))
        assertTrue(line, line.contains("1. Token 500 ms"))
        assertTrue(line, line.contains("Satz→TTS 0 ms"))
        assertTrue(line, line.contains("1. Ton 200 ms"))
        assertTrue(line, line.contains("gesamt 1000 ms"))
    }

    @Test
    fun aTurnThatNeverSoundsIsStillReportedWithDashes() = runTest {
        val log = VoiceLatencyLog()
        val r = rig(latency = log)
        r.listener.say(VoiceEvent.Recognizing)
        r.listener.say(VoiceEvent.Heard("Hallo"))
        runCurrent()
        r.conv.tap() // interrupt while thinking
        runCurrent()
        val line = log.lines.value.single()
        assertTrue(line, line.contains("1. Ton –"))
    }

    @Test
    fun theLogKeepsOnlyTheLastTurns() {
        val log = VoiceLatencyLog(keep = 3)
        repeat(5) { log.add("t$it") }
        assertEquals(listOf("t2", "t3", "t4"), log.lines.value)
        log.clear()
        assertTrue(log.lines.value.isEmpty())
    }

    @Test
    fun theSpeechSocketIsWarmedAsSoonAsTheTurnIsSent() = runTest {
        val r = rig()
        assertEquals(0, r.speaker.warmUps)
        r.listener.say(VoiceEvent.Heard("Hallo"))
        runCurrent()
        assertEquals("warmed before any sentence exists", 1, r.speaker.warmUps)
        assertTrue(r.speaker.sessions.isEmpty())
    }
}
