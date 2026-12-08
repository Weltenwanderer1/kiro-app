package app.kiro.voice

import app.kiro.voice.VoiceEffect.CancelListening
import app.kiro.voice.VoiceEffect.FinishListening
import app.kiro.voice.VoiceEffect.Release
import app.kiro.voice.VoiceEffect.StartBargeWatch
import app.kiro.voice.VoiceEffect.StartListening
import app.kiro.voice.VoiceEffect.StopBargeWatch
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
        assertEquals(listOf<VoiceEffect>(StopBargeWatch, StartListening), r.take())
    }

    @Test
    fun withoutHandsFreeTheModeWaitsForATapAfterTheAnswer() {
        val r = speaking(handsFree = false)
        r.take()
        r.send(VoiceEvent.ReplyFinished())
        assertEquals(Phase.PAUSED, r.ui.phase)
        assertEquals("only the detector microphone is closed", listOf<VoiceEffect>(StopBargeWatch), r.take())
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
        assertEquals(listOf<VoiceEffect>(StopBargeWatch, StopReply, StartListening), r.take())
    }

    @Test
    fun theNextTurnAfterAnInterruptionCarriesTheFlagExactlyOnce() {
        val r = speaking()
        r.take()
        r.send(VoiceEvent.Tap, VoiceEvent.Heard("Nein, ich meinte etwas anderes"))
        assertEquals(listOf<VoiceEffect>(StopBargeWatch, StopReply, StartListening, Submit("Nein, ich meinte etwas anderes", interrupted = true)), r.take())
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
        assertEquals(listOf<VoiceEffect>(StopBargeWatch, StopReply), r.take())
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
    fun handsFreeHasNoTurnLimit() {
        val r = listening()
        repeat(20) { i ->
            r.send(VoiceEvent.Heard("Satz ${i + 1}"), VoiceEvent.SpeechStarted, VoiceEvent.ReplyFinished())
            assertEquals("follow-up ${i + 1} listens", Phase.LISTENING, r.ui.phase)
            assertTrue(StartListening in r.take())
        }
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
            val wasSpeaking = r.ui.phase == Phase.SPEAKING
            r.send(VoiceEvent.End)
            assertEquals(Phase.ENDED, r.ui.phase)
            val expected = if (r.ui.phase == Phase.ENDED && wasSpeaking) listOf(StopBargeWatch, Release) else listOf(Release)
            assertEquals(expected, r.take())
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

    // ---- barge-in (talking over Kiro) ------------------------------------------------------------------------------------

    @Test
    fun enteringSpeakingStartsTheBargeWatch() {
        val r = thinking()
        r.send(VoiceEvent.SpeechStarted)
        assertEquals(Phase.SPEAKING, r.ui.phase)
        assertEquals(listOf<VoiceEffect>(StartBargeWatch), r.take())
        // a second "speech started" changes nothing and starts nothing again
        r.send(VoiceEvent.SpeechStarted)
        assertTrue(r.take().isEmpty())
    }

    @Test
    fun bargeInWhileSpeakingCutsLikeATapAndListensAtOnce() {
        val r = speaking()
        r.take()
        r.send(VoiceEvent.BargeIn)
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertTrue(r.ui.interruptedNext)
        // detector microphone closed first, then the reply stops, then the recognizer opens
        assertEquals(listOf<VoiceEffect>(StopBargeWatch, StopReply, StartListening), r.take())
    }

    @Test
    fun bargeInListensEvenWithoutHandsFree() {
        val r = speaking(handsFree = false)
        r.take()
        r.send(VoiceEvent.BargeIn)
        assertEquals(Phase.LISTENING, r.ui.phase)
        assertFalse(r.ui.handsFree)
        assertEquals(listOf<VoiceEffect>(StopBargeWatch, StopReply, StartListening), r.take())
    }

    @Test
    fun theWordAfterABargeInGoesOutAsInterrupted() {
        val r = speaking()
        r.take()
        r.send(VoiceEvent.BargeIn, VoiceEvent.Heard("Nein, warte mal"))
        assertEquals(Submit("Nein, warte mal", interrupted = true), r.take().last())
        assertFalse(r.ui.interruptedNext)
    }

    @Test
    fun bargeInOutsideSpeakingDoesNothing() {
        for (setup in listOf({ Run().send() }, { listening() }, { thinking() }, { listening(false).send(VoiceEvent.NoSpeech).also { it.take() } })) {
            val r = setup()
            r.take()
            val before = r.ui
            r.send(VoiceEvent.BargeIn)
            assertEquals(before, r.ui)
            assertTrue("no effects in ${before.phase}", r.take().isEmpty())
        }
        val ended = speaking().send(VoiceEvent.End)
        ended.take()
        ended.send(VoiceEvent.BargeIn)
        assertEquals(Phase.ENDED, ended.ui.phase)
        assertTrue(ended.take().isEmpty())
    }

    @Test
    fun everyWayOutOfSpeakingStopsTheWatchBeforeAnythingElse() {
        fun out(vararg e: VoiceEvent, handsFree: Boolean = true): List<VoiceEffect> = speaking(handsFree).also { it.take() }.send(*e).take()

        assertEquals(listOf<VoiceEffect>(StopBargeWatch, StopReply, StartListening), out(VoiceEvent.Tap))
        assertEquals(listOf<VoiceEffect>(StopBargeWatch, StopReply), out(VoiceEvent.Tap, handsFree = false))
        assertEquals(listOf<VoiceEffect>(StopBargeWatch, StartListening), out(VoiceEvent.ReplyFinished()))
        assertEquals(listOf<VoiceEffect>(StopBargeWatch), out(VoiceEvent.ReplyFinished(), handsFree = false))
        assertEquals(listOf<VoiceEffect>(StopBargeWatch, StopReply), out(VoiceEvent.SubmitFailed("kaputt")))
        assertEquals(listOf<VoiceEffect>(StopBargeWatch, Release), out(VoiceEvent.End))
    }

    @Test
    fun theWatchIsOnlyOpenWhileSpeaking() {
        // over a whole round trip the watch effects come in strict start/stop pairs
        val r = Run().send(VoiceEvent.Begin, VoiceEvent.Heard("Hallo"), VoiceEvent.SpeechStarted, VoiceEvent.ReplyFinished(),
            VoiceEvent.Heard("Nochmal"), VoiceEvent.SpeechStarted, VoiceEvent.BargeIn, VoiceEvent.Heard("Und weiter"), VoiceEvent.SpeechStarted, VoiceEvent.End)
        val watch = r.take().filter { it == StartBargeWatch || it == StopBargeWatch }
        assertEquals(listOf<VoiceEffect>(StartBargeWatch, StopBargeWatch, StartBargeWatch, StopBargeWatch, StartBargeWatch, StopBargeWatch), watch)
    }

    @Test
    fun withBargeInSwitchedOffNoWatchIsEverStarted() {
        val r = Run(VoiceUi(bargeIn = false)).send(VoiceEvent.Begin, VoiceEvent.Heard("Hallo"), VoiceEvent.SpeechStarted)
        assertTrue(r.take().none { it == StartBargeWatch || it == StopBargeWatch })
        r.send(VoiceEvent.ReplyFinished())
        assertTrue(r.take().none { it == StopBargeWatch })
    }

    @Test
    fun theSwitchOpensAndClosesTheWatchWhileSpeaking() {
        val r = speaking()
        r.take()
        r.send(VoiceEvent.SetBargeIn(false))
        assertFalse(r.ui.bargeIn)
        assertEquals(listOf<VoiceEffect>(StopBargeWatch), r.take())
        r.send(VoiceEvent.SetBargeIn(true))
        assertEquals(listOf<VoiceEffect>(StartBargeWatch), r.take())
        // outside SPEAKING the switch only stores the choice
        val l = listening().send(VoiceEvent.SetBargeIn(false))
        assertTrue(l.take().isEmpty())
        assertFalse(l.ui.bargeIn)
    }
}

/** 0.6: the rules for a conversation that nobody can tap (screen off, locked). */
class VoiceMachineBackgroundTest {
    private fun bg(handsFree: Boolean = true): VoiceUi = VoiceMachine.reduce(VoiceUi(handsFree = handsFree), VoiceEvent.Begin).ui
        .let { VoiceMachine.reduce(it, VoiceEvent.SetBackground(true)).ui }

    @Test fun `silence keeps listening - even when hands-free is off and after many rounds`() {
        var ui = bg(handsFree = false)
        repeat(10) {
            val step = VoiceMachine.reduce(ui, VoiceEvent.Heard(""))
            assertEquals(Phase.LISTENING, step.ui.phase)
            assertEquals(listOf<VoiceEffect>(StartListening), step.effects)
            ui = step.ui
        }
    }

    @Test fun `on screen silence still pauses after the usual rounds`() {
        var ui = VoiceMachine.reduce(VoiceUi(handsFree = false), VoiceEvent.Begin).ui
        ui = VoiceMachine.reduce(ui, VoiceEvent.Heard("")).ui
        assertEquals(Phase.PAUSED, ui.phase)
    }

    @Test fun `a failure that would wait for a tap ends the conversation with its notice`() {
        val step = VoiceMachine.reduce(bg(), VoiceEvent.ListenFailed("Das Mikrofon ist belegt", fatal = true))
        assertEquals(Phase.ENDED, step.ui.phase)
        assertEquals("Das Mikrofon ist belegt", step.ui.notice)
        assertTrue(VoiceEffect.Release in step.effects)
    }

    @Test fun `the idle timeout ends it`() {
        val step = VoiceMachine.reduce(bg(), VoiceEvent.IdleTimeout)
        assertEquals(Phase.ENDED, step.ui.phase)
        assertTrue(VoiceEffect.Release in step.effects)
    }

    @Test fun `farewell commands end it, longer sentences do not`() {
        for (w in listOf("Tschüss Kiro", "tschüss, Kiro!", "Ende", "Auf Wiedersehen", "Gespräch beenden")) {
            assertTrue(w, VoiceCommands.isEnd(w))
            val step = VoiceMachine.reduce(bg(), VoiceEvent.Heard(w))
            assertEquals(w, Phase.ENDED, step.ui.phase)
            assertTrue(step.effects.none { it is VoiceEffect.Submit })
        }
        for (w in listOf("das Ende der Welt", "Wie spät ist es", "tschüss sagen auf Italienisch")) assertFalse(w, VoiceCommands.isEnd(w))
    }

    @Test fun `the live conversation ends by voice in all the spoken variants (0_9_9)`() {
        val ends = listOf(
            // the old ones stay
            "Tschüss Kiro", "tschüss, Kiro!", "Ende", "Auf Wiedersehen", "Gespräch beenden", "Kiro beenden", "Beenden", "tschüs", "Tschuess Kiro",
            // new targets, with beenden and stoppen
            "Live-Chat beenden", "live chat beenden", "Livechat beenden", "Live-Gespräch beenden", "Live Modus beenden", "Chat beenden",
            "Unterhaltung beenden", "Live-Chat stoppen", "Livechat stoppen", "Live-Gespräch stoppen", "Live-Modus stoppen", "Chat stoppen",
            "Unterhaltung stoppen", "Gespräch stoppen", "Stopp", "Stop", "stopp!",
            // filler words in front and behind
            "Kiro, Gespräch beenden bitte", "Okay, Live-Chat beenden", "Live Chat beenden, danke", "Hey Kiro, Chat beenden", "ok kiro stopp",
            "So, jetzt Live-Gespräch beenden", "Stopp bitte", "Kiro stop", "okay hey kiro bitte jetzt Ende danke", "Gespräch beenden. Danke!",
        )
        for (w in ends) {
            assertTrue(w, VoiceCommands.isEnd(w))
            val step = VoiceMachine.reduce(bg(), VoiceEvent.Heard(w))
            assertEquals(w, Phase.ENDED, step.ui.phase)
            assertTrue(w, step.effects.none { it is VoiceEffect.Submit })
        }
    }

    @Test fun `what is not an ending goes on to the server (0_9_9)`() {
        val keep = listOf(
            "Timer beenden", "Navigation beenden", "Wie kann ich das Gespräch beenden?", "das Ende der Welt", "beende den Wecker",
            "Wie spät ist es", "tschüss sagen auf Italienisch", "Musik stoppen", "Stoppe den Timer", "Chat mit Anna beenden",
            "Kannst du das Gespräch mit Anna beenden", "Gespräch", "Live-Chat", "okay", "Kiro", "hey kiro", "bitte", "", "   ", "danke so",
            "Stopp den Timer", "beenden Timer",
        )
        for (w in keep) {
            assertFalse(w, VoiceCommands.isEnd(w))
            if (w.isNotBlank()) {
                val step = VoiceMachine.reduce(bg(), VoiceEvent.Heard(w))
                assertEquals(w, Phase.THINKING, step.ui.phase)
                assertTrue(w, step.effects.any { it is VoiceEffect.Submit })
            }
        }
    }
}
