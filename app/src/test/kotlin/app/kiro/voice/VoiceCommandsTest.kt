package app.kiro.voice

import androidx.test.core.app.ApplicationProvider
import app.kiro.i18n.AppLanguage
import app.kiro.i18n.Lang
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The voice end commands in English, German and Spanish (0.9.12). Whole-utterance matching, filler words, accents folded for
 * English and Spanish; German behaves exactly as it did in 0.9.9-0.9.11. The language sets are passed in, so no Android is needed
 * except for the one test that reads the app language.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceCommandsTest {
    private val de = setOf(AppLanguage.GERMAN)
    private val en = setOf(AppLanguage.GERMAN, AppLanguage.ENGLISH)
    private val es = setOf(AppLanguage.GERMAN, AppLanguage.SPANISH)

    // ---- English --------------------------------------------------------------------------------------------------------------

    @Test fun `English end commands end the conversation`() {
        val ends = listOf(
            "end live chat", "End chat", "end conversation", "end the conversation", "End the live chat.", "stop", "Stop!", "stop talking",
            "goodbye", "Bye bye", "finish the chat", "stop the conversation", "end live conversation", "end this chat", "quit chat", "end",
            "see you later",
            // filler words in front and behind
            "Kiro, end the conversation please", "Okay, stop", "hey kiro stop", "stop now", "End chat, thanks!", "ok kiro, goodbye",
            "please end live chat", "stop, thank you", "so, end the conversation now",
        )
        for (w in ends) assertTrue(w, VoiceCommands.isEnd(w, en))
    }

    @Test fun `English sentences that merely contain a command go to the agent`() {
        val keep = listOf(
            "stop the timer", "stop the music", "end the meeting", "end the call", "stop the alarm", "finish the report", "quit the app",
            "end this meeting", "what does end mean", "the end of the world", "stop by the store", "how do I end the conversation",
            "chat with Anna", "end chat with Anna", "stop talking to me like that", "goodbye kiss", "cancel the timer", "end navigation",
            // fillers or targets alone are not commands
            "chat", "conversation", "live chat", "please", "okay", "kiro", "hey kiro", "thanks", "", "   ", "thank you so",
        )
        for (w in keep) assertFalse(w, VoiceCommands.isEnd(w, en))
    }

    // ---- Spanish --------------------------------------------------------------------------------------------------------------

    @Test fun `Spanish end commands end the conversation`() {
        val ends = listOf(
            "terminar chat", "termina la conversación", "finalizar conversación", "terminar la conversación", "finaliza la conversación en vivo",
            "para", "¡Basta!", "detente", "Detén", "parar la conversación", "detener el chat", "terminar chat en vivo", "fin", "adiós", "hasta luego",
            "termina el chat en directo", "parar charla", "stop", "chao",
            // accents are optional, case does not matter
            "TERMINA LA CONVERSACION", "adios", "deten la conversacion",
            // filler words in front and behind
            "Kiro, termina la conversación por favor", "vale, para", "oye kiro detente", "basta ya", "terminar chat, gracias", "muchas gracias, adiós",
            "por favor finaliza la conversación",
        )
        for (w in ends) assertTrue(w, VoiceCommands.isEnd(w, es))
    }

    @Test fun `Spanish sentences that merely contain a command go to the agent`() {
        val keep = listOf(
            "parar el temporizador", "detén la música", "termina la reunión", "para el temporizador", "para la música", "finalizar la llamada",
            "terminar el informe", "cómo termino la conversación", "el fin del mundo", "adiós a la tristeza", "detén el reloj", "termina el chat con Ana",
            "chat con Ana", "para de llorar", "basta de ruido",
            // fillers or targets alone are not commands
            "chat", "conversación", "por favor", "vale", "kiro", "hey kiro", "gracias", "", "   ", "muchas gracias",
        )
        for (w in keep) assertFalse(w, VoiceCommands.isEnd(w, es))
    }

    // ---- German: unchanged ----------------------------------------------------------------------------------------------------

    @Test fun `German behaves exactly as before`() {
        val ends = listOf(
            "Tschüss Kiro", "tschüss, Kiro!", "Ende", "Auf Wiedersehen", "Gespräch beenden", "Kiro beenden", "Beenden", "tschüs", "Tschuess Kiro",
            "Live-Chat beenden", "live chat beenden", "Livechat beenden", "Live-Gespräch beenden", "Live Modus beenden", "Chat beenden",
            "Unterhaltung beenden", "Live-Chat stoppen", "Livechat stoppen", "Live-Gespräch stoppen", "Live-Modus stoppen", "Chat stoppen",
            "Unterhaltung stoppen", "Gespräch stoppen", "Stopp", "Stop", "stopp!",
            "Kiro, Gespräch beenden bitte", "Okay, Live-Chat beenden", "Live Chat beenden, danke", "Hey Kiro, Chat beenden", "ok kiro stopp",
            "So, jetzt Live-Gespräch beenden", "Stopp bitte", "Kiro stop", "okay hey kiro bitte jetzt Ende danke", "Gespräch beenden. Danke!",
        )
        for (w in ends) assertTrue(w, VoiceCommands.isEnd(w, de))
        val keep = listOf(
            "Timer beenden", "Navigation beenden", "Wie kann ich das Gespräch beenden?", "das Ende der Welt", "beende den Wecker",
            "Wie spät ist es", "tschüss sagen auf Italienisch", "Musik stoppen", "Stoppe den Timer", "Chat mit Anna beenden",
            "Kannst du das Gespräch mit Anna beenden", "Gespräch", "Live-Chat", "okay", "Kiro", "hey kiro", "bitte", "", "   ", "danke so",
            "Stopp den Timer", "beenden Timer",
        )
        for (w in keep) assertFalse(w, VoiceCommands.isEnd(w, de))
    }

    @Test fun `German keeps its exact spelling rules - no accent folding, so only the listed spellings count`() {
        // The German list has "tschüss", "tschüs" and "tschuess"; folding would make "tschuss" an ending too.
        assertTrue(VoiceCommands.isEnd("tschuess", de))
        assertFalse(VoiceCommands.isEnd("tschuss", de))
        assertFalse(VoiceCommands.isEnd("gesprach beenden", de))
    }

    // ---- the languages work together --------------------------------------------------------------------------------------------

    @Test fun `with English active the German commands still end the conversation`() {
        for (w in listOf("Tschüss Kiro", "Gespräch beenden", "Live-Chat beenden", "Ende", "Stopp", "Kiro, Chat beenden bitte")) assertTrue(w, VoiceCommands.isEnd(w, en))
        for (w in listOf("Timer beenden", "Stopp den Timer", "Musik stoppen")) assertFalse(w, VoiceCommands.isEnd(w, en))
    }

    @Test fun `with Spanish active the German commands still end the conversation`() {
        for (w in listOf("Tschüss Kiro", "Gespräch beenden", "Live-Chat beenden", "Ende", "Stopp")) assertTrue(w, VoiceCommands.isEnd(w, es))
        for (w in listOf("Timer beenden", "Stopp den Timer", "Musik stoppen")) assertFalse(w, VoiceCommands.isEnd(w, es))
    }

    @Test fun `with German active only German counts`() {
        for (w in listOf("end chat", "end the conversation", "goodbye", "terminar chat", "termina la conversación", "adiós", "basta", "detente")) {
            assertFalse(w, VoiceCommands.isEnd(w, de))
        }
        // "stop" and "stopp" are German as well
        assertTrue(VoiceCommands.isEnd("stop", de))
    }

    @Test fun `English and Spanish commands do not leak into each other`() {
        assertFalse(VoiceCommands.isEnd("terminar chat", en))
        assertFalse(VoiceCommands.isEnd("end the conversation", es))
        assertFalse(VoiceCommands.isEnd("goodbye", es))
        assertFalse(VoiceCommands.isEnd("adiós", en))
    }

    @Test fun `accepted is German plus the language shown`() {
        assertEquals(setOf(AppLanguage.GERMAN), VoiceCommands.accepted(AppLanguage.GERMAN))
        assertEquals(setOf(AppLanguage.GERMAN, AppLanguage.ENGLISH), VoiceCommands.accepted(AppLanguage.ENGLISH))
        assertEquals(setOf(AppLanguage.GERMAN, AppLanguage.SPANISH), VoiceCommands.accepted(AppLanguage.SPANISH))
        assertEquals(setOf(AppLanguage.GERMAN), VoiceCommands.accepted(AppLanguage.SYSTEM))
    }

    // ---- the default reads the language of the app -------------------------------------------------------------------------------

    @Test fun `the default languages follow the app language`() {
        // These tests run with the German locale: German only.
        assertEquals(setOf(AppLanguage.GERMAN), VoiceCommands.accepted())
        assertTrue(VoiceCommands.isEnd("Gespräch beenden"))
        assertFalse(VoiceCommands.isEnd("end the conversation"))

        Lang.set(AppLanguage.ENGLISH)
        assertEquals(setOf(AppLanguage.GERMAN, AppLanguage.ENGLISH), VoiceCommands.accepted())
        assertTrue(VoiceCommands.isEnd("end the conversation"))
        assertTrue(VoiceCommands.isEnd("Gespräch beenden"))
        assertFalse(VoiceCommands.isEnd("stop the timer"))
        assertFalse(VoiceCommands.isEnd("terminar chat"))

        Lang.set(AppLanguage.SPANISH)
        assertTrue(VoiceCommands.isEnd("termina la conversación"))
        assertTrue(VoiceCommands.isEnd("Gespräch beenden"))
        assertFalse(VoiceCommands.isEnd("parar el temporizador"))
        assertFalse(VoiceCommands.isEnd("end the conversation"))
    }

    @Test fun `the talk machine ends on the command of the language shown and sends the rest to the agent`() {
        Lang.set(AppLanguage.ENGLISH)
        fun heard(w: String) = VoiceMachine.reduce(VoiceUi(phase = Phase.LISTENING), VoiceEvent.Heard(w))
        for (w in listOf("end the conversation", "stop", "Tschüss Kiro")) {
            val s = heard(w)
            assertEquals(w, Phase.ENDED, s.ui.phase)
            assertTrue(w, s.effects.none { it is VoiceEffect.Submit })
        }
        for (w in listOf("stop the timer", "stop the music", "end the meeting")) {
            val s = heard(w)
            assertEquals(w, Phase.THINKING, s.ui.phase)
            assertTrue(w, s.effects.any { it is VoiceEffect.Submit })
        }
    }

    @Test fun `the Spanish restart words are caught while locked`() {
        for (s in listOf("reinicia el servidor", "Reiniciar el gateway", "haz un reinicio", "reinicio")) assertTrue(s, SpokenRestart.matches(s))
        for (s in listOf("qué hora es", "pon un temporizador de diez minutos", "cuéntame algo nuevo")) assertFalse(s, SpokenRestart.matches(s))
    }

    @Test fun `the app context is the German test locale`() {
        // Guards the assumption of the default-language test above.
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals("de", ctx.resources.configuration.locales[0].language)
    }
}
