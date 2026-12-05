package app.kiro.voice

import app.kiro.voice.VoiceEffect.CancelListening
import app.kiro.voice.VoiceEffect.FinishListening
import app.kiro.voice.VoiceEffect.Release
import app.kiro.voice.VoiceEffect.StartListening
import app.kiro.voice.VoiceEffect.StopReply
import app.kiro.voice.VoiceEffect.Submit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules of the talk mode, no Android and no coroutines involved. */
class VoiceMachineTest {

    /** Feeds events one after the other and collects what the runner would be asked to do. */
    private class Run(var ui: VoiceUi = VoiceUi()) {
        val effects = mutableListOf<VoiceEffect>()
        fun send(vararg events: VoiceEvent): Run {
            for (e in events) {
                val step = VoiceMachine.reduce(ui, e)
                ui = step.ui
                effects += step.effects
            }
            return this
        }
        fun take(): List<VoiceEffect> = effects.toList().also { effects.clear() }
    }

    private fun listening(handsFree: Boolean = true) = Run(VoiceUi(handsFree = handsFree)).send(VoiceEvent.Begin).also { it.take() }
    private fun thinking(handsFree: Boolean = true, text: String = "Wie spät ist es") =
        listening(handsFree).send(VoiceEvent.Heard(text)).also { it.take() }
    private fun speaking(handsFree: Boolean = true) = thinking(handsFree).send(VoiceEvent.SpeechStarted)

    @Test
    fun beginStartsListening() {
        val r = Run().send(VoiceEvent.Begin)
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertEquals(listOf<VoiceEffect>(StartListening), r.take())
    }

    @Test
    fun partialTextIsShownWhileListening() {
        val r = listening().send(VoiceEvent.Partial("wie spät"))
        assertEquals("wie spät", r.ui.partial)
        assertEquals(Phase.LISTENING, r.ui.phase)
    }

    @Test
    fun heardTextIsSentAsASpokenTurn() {
        val r = listening().send(VoiceEvent.Heard("  Wie spät ist es  "))
        assertEquals(Phase.THINKING, r.ui.phase)
        assertEquals("Wie spät ist es", r.ui.sent)
        assertEquals(listOf<VoiceEffect>(Submit("Wie spät ist es", interrupted = false)), r.take())
    }

    @Test
    fun theFullHandsFreeRoundTrip() {
        val r = listening()
        r.send(VoiceEvent.Heard("Hallo"))
        assertEquals(Phase.THINKING, r.ui.phase)
        r.send(VoiceEvent.SpeechStarted)
        assertEquals(Phase.SPEAKING, r.ui.phase)
        r.take()
        r.send(VoiceEvent.ReplyFinished())
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertEquals(listOf<VoiceEffect>(StartListening), r.take())
    }

    @Test
    fun withoutHandsFreeTheModeWaitsForATapAfterTheAnswer() {
        val r = speaking(handsFree = false)
        r.send(VoiceEvent.ReplyFinished())
        assertEquals(Phase.PAUSED, r.ui.phase)
        assertTrue(r.take().isEmpty())
        r.send(VoiceEvent.Tap)
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertEquals(listOf<VoiceEffect>(StartListening), r.take())
    }

    @Test
    fun anAnswerWithoutSpeechGoesStraightBackToListening() {
        val r = thinking().send(VoiceEvent.ReplyFinished())
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertEquals(listOf<VoiceEffect>(StartListening), r.take())
    }

    @Test
    fun tapWhileSpeakingInterruptsAndListensAgainHandsFree() {
        val r = speaking()
        r.take()
        r.send(VoiceEvent.Tap)
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertTrue(r.ui.interruptedNext)
        assertEquals(listOf<VoiceEffect>(StopReply, StartListening), r.take())
    }

    @Test
    fun theNextTurnAfterAnInterruptionCarriesTheFlagExactlyOnce() {
        val r = speaking()
        r.take()
        r.send(VoiceEvent.Tap, VoiceEvent.Heard("Nein, ich meinte etwas anderes"))
        assertEquals(listOf<VoiceEffect>(StopReply, StartListening, Submit("Nein, ich meinte etwas anderes", interrupted = true)), r.take())
        assertFalse(r.ui.interruptedNext)
        r.send(VoiceEvent.SpeechStarted, VoiceEvent.ReplyFinished(), VoiceEvent.Heard("Danke"))
        assertEquals(Submit("Danke", interrupted = false), r.take().last())
    }

    @Test
    fun tapWhileThinkingCancelsTheTurnToo() {
        val r = thinking()
        r.send(VoiceEvent.Tap)
        assertEquals(listOf<VoiceEffect>(StopReply, StartListening), r.take())
        assertTrue(r.ui.interruptedNext)
    }

    @Test
    fun interruptingWithoutHandsFreePauses() {
        val r = speaking(handsFree = false)
        r.take()
        r.send(VoiceEvent.Tap)
        assertEquals(Phase.PAUSED, r.ui.phase)
        assertEquals(listOf<VoiceEffect>(StopReply), r.take())
        assertTrue(r.ui.interruptedNext)
    }

    @Test
    fun silenceTwiceInARowPausesTheHandsFreeMode() {
        val r = listening()
        r.send(VoiceEvent.NoSpeech)
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertEquals(listOf<VoiceEffect>(StartListening), r.take())
        r.send(VoiceEvent.NoSpeech)
        assertEquals(Phase.PAUSED, r.ui.phase)
        assertEquals(listOf<VoiceEffect>(CancelListening), r.take())
        r.send(VoiceEvent.Tap)
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertEquals(0, r.ui.silentRounds)
    }

    @Test
    fun handsFreePausesAfterFiveFollowUpTurnsWithoutATap() {
        val r = listening()
        // turn 1 was started by the tap; each finished reply starts the next one by itself
        repeat(VoiceMachine.MAX_AUTO_TURNS) { i ->
            r.send(VoiceEvent.Heard("Satz ${i + 1}"), VoiceEvent.ReplyFinished())
            assertEquals("follow-up ${i + 1} listens", Phase.LISTENING, r.ui.phase)
        }
        r.take()
        r.send(VoiceEvent.Heard("Dauergeräusch"), VoiceEvent.ReplyFinished())
        assertEquals(Phase.PAUSED, r.ui.phase)
        assertTrue(r.ui.notice!!.contains("tippen"))
        assertTrue("microphone stays closed", StartListening !in r.take())
        // a tap is a fresh start
        r.send(VoiceEvent.Tap)
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertEquals(0, r.ui.autoTurns)
    }

    @Test
    fun aTapDuringTheAnswerResetsTheFollowUpCount() {
        val r = listening()
        repeat(4) { r.send(VoiceEvent.Heard("x"), VoiceEvent.ReplyFinished()) }
        r.send(VoiceEvent.Heard("y"), VoiceEvent.SpeechStarted, VoiceEvent.Tap) // interrupt
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertEquals(0, r.ui.autoTurns)
    }

    @Test
    fun anUtteranceBetweenSilencesResetsTheCount() {
        val r = listening()
        r.send(VoiceEvent.NoSpeech, VoiceEvent.Heard("Hallo"), VoiceEvent.ReplyFinished(), VoiceEvent.NoSpeech)
        assertEquals(Phase.LISTENING, r.ui.phase)
    }

    @Test
    fun withoutHandsFreeOneSilenceIsEnough() {
        val r = listening(handsFree = false).send(VoiceEvent.NoSpeech)
        assertEquals(Phase.PAUSED, r.ui.phase)
    }

    @Test
    fun anEmptyTranscriptCountsAsSilence() {
        val r = listening().send(VoiceEvent.Heard("   "))
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertEquals(1, r.ui.silentRounds)
        assertEquals(listOf<VoiceEffect>(StartListening), r.take())
    }

    @Test
    fun tapWhileListeningSendsWhatWasHeardOrPausesIfNothingWas() {
        val heard = listening().send(VoiceEvent.Partial("wie wird das wetter"), VoiceEvent.Tap)
        assertEquals(Phase.LISTENING, heard.ui.phase)
        assertTrue(heard.ui.recognizing)
        assertEquals(listOf<VoiceEffect>(FinishListening), heard.take())

        val nothing = listening().send(VoiceEvent.Tap)
        assertEquals(Phase.PAUSED, nothing.ui.phase)
        assertEquals(listOf<VoiceEffect>(CancelListening), nothing.take())
    }

    @Test
    fun endFromAnyPhaseReleasesAndNothingRevivesIt() {
        for (r in listOf(Run(), listening(), thinking(), speaking(), listening().send(VoiceEvent.Tap))) {
            r.take()
            r.send(VoiceEvent.End)
            assertEquals(Phase.ENDED, r.ui.phase)
            assertEquals(listOf<VoiceEffect>(Release), r.take())
            r.send(VoiceEvent.Tap, VoiceEvent.Heard("hallo"), VoiceEvent.Begin, VoiceEvent.End, VoiceEvent.SpeechStarted)
            assertEquals(Phase.ENDED, r.ui.phase)
            assertTrue("no effects after the end", r.take().isEmpty())
        }
    }

    @Test
    fun fatalListenErrorEndsWithTheMessageAndFreesTheMicrophone() {
        val r = listening().send(VoiceEvent.ListenFailed("Mikrofon-Erlaubnis fehlt", fatal = true))
        assertEquals(Phase.ENDED, r.ui.phase)
        assertEquals("Mikrofon-Erlaubnis fehlt", r.ui.notice)
        assertEquals(listOf<VoiceEffect>(Release), r.take())
    }

    @Test
    fun transientListenErrorPausesWithTheMessage() {
        val r = listening().send(VoiceEvent.ListenFailed("Spracherkennung ist gerade nicht erreichbar", fatal = false))
        assertEquals(Phase.PAUSED, r.ui.phase)
        assertEquals("Spracherkennung ist gerade nicht erreichbar", r.ui.notice)
        assertEquals(listOf<VoiceEffect>(CancelListening), r.take())
        r.send(VoiceEvent.Tap)
        assertNull("a fresh try clears the old message", r.ui.notice)
    }

    @Test
    fun aFailedSendPausesWithTheMessageAndStopsTheTurn() {
        val r = thinking().send(VoiceEvent.SubmitFailed("Keine Verbindung – Senden fehlgeschlagen"))
        assertEquals(Phase.PAUSED, r.ui.phase)
        assertEquals("Keine Verbindung – Senden fehlgeschlagen", r.ui.notice)
        assertEquals(listOf<VoiceEffect>(StopReply), r.take())
    }

    @Test
    fun callbacksThatArriveInTheWrongPhaseAreIgnored() {
        val thinking = thinking()
        thinking.send(VoiceEvent.Heard("zu spät"), VoiceEvent.NoSpeech, VoiceEvent.Partial("x"), VoiceEvent.ListenFailed("egal", true))
        assertEquals(Phase.THINKING, thinking.ui.phase)
        assertTrue(thinking.take().isEmpty())

        val listening = listening().send(VoiceEvent.SpeechStarted, VoiceEvent.ReplyFinished(), VoiceEvent.SubmitFailed("alt"))
        assertEquals(Phase.LISTENING, listening.ui.phase)
        assertTrue(listening.take().isEmpty())

        val paused = listening().send(VoiceEvent.Tap)
        paused.take()
        paused.send(VoiceEvent.Heard("hallo"), VoiceEvent.NoSpeech, VoiceEvent.ReplyFinished())
        assertEquals(Phase.PAUSED, paused.ui.phase)
        assertTrue(paused.take().isEmpty())
    }

    @Test
    fun aProblemDuringTheTurnSurvivesTheEndOfTheReply() {
        val r = speaking().send(VoiceEvent.Notice("Vorlesen nicht möglich"), VoiceEvent.ReplyFinished())
        assertEquals("Vorlesen nicht möglich", r.ui.notice)
        assertEquals(Phase.LISTENING, r.ui.phase)
        val own = speaking().send(VoiceEvent.Notice("a"), VoiceEvent.ReplyFinished("b"))
        assertEquals("b", own.ui.notice)
    }

    @Test
    fun theNextUtteranceClearsOldMessages() {
        val r = listening().send(VoiceEvent.Notice("alt"), VoiceEvent.Heard("neu"))
        assertNull(r.ui.notice)
    }

    @Test
    fun handsFreeCanBeSwitchedAnytime() {
        val r = speaking().send(VoiceEvent.SetHandsFree(false), VoiceEvent.ReplyFinished())
        assertEquals(Phase.PAUSED, r.ui.phase)
        r.send(VoiceEvent.SetHandsFree(true))
        assertTrue(r.ui.handsFree)
    }

    @Test
    fun theLanguagePackOfferIsAcceptedOnceAndTriggersTheDownload() {
        val r = listening().send(VoiceEvent.ModelOffer(true))
        assertTrue(r.ui.modelOffer)
        r.send(VoiceEvent.AcceptOffer)
        assertFalse(r.ui.modelOffer)
        assertEquals(listOf<VoiceEffect>(VoiceEffect.DownloadModel), r.take())
        r.send(VoiceEvent.AcceptOffer)
        assertTrue(r.take().isEmpty())
    }
}
