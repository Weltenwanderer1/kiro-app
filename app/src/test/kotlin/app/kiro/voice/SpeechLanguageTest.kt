package app.kiro.voice

import app.kiro.i18n.AppLanguage
import org.junit.Assert.assertEquals
import org.junit.Test

/** The language the speech recognizers are asked for follows the app language; German stays what it always was. */
class SpeechLanguageTest {
    @Test fun `Android recognizer tags per app language`() {
        assertEquals(listOf("de-AT", "de-DE"), SpeechLanguage.recognizerTags(AppLanguage.GERMAN))
        assertEquals(listOf("en-US", "en-GB"), SpeechLanguage.recognizerTags(AppLanguage.ENGLISH))
        assertEquals(listOf("es-ES", "es-US"), SpeechLanguage.recognizerTags(AppLanguage.SPANISH))
    }

    @Test fun `Whisper language code and language pack prefix per app language`() {
        assertEquals("de", SpeechLanguage.code(AppLanguage.GERMAN))
        assertEquals("en", SpeechLanguage.code(AppLanguage.ENGLISH))
        assertEquals("es", SpeechLanguage.code(AppLanguage.SPANISH))
    }

    @Test fun `the tags start with the code of the same language`() {
        for (l in listOf(AppLanguage.GERMAN, AppLanguage.ENGLISH, AppLanguage.SPANISH)) {
            for (tag in SpeechLanguage.recognizerTags(l)) assertEquals(SpeechLanguage.code(l), tag.substringBefore('-'))
        }
    }

    @Test fun `an unresolved system language falls back to German, as before 0_9_12`() {
        assertEquals(listOf("de-AT", "de-DE"), SpeechLanguage.recognizerTags(AppLanguage.SYSTEM))
        assertEquals("de", SpeechLanguage.code(AppLanguage.SYSTEM))
    }
}
