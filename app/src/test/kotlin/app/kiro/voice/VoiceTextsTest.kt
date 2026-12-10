package app.kiro.voice

import android.app.NotificationManager
import android.content.Context
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.core.app.ApplicationProvider
import app.kiro.i18n.AppLanguage
import app.kiro.i18n.Lang
import app.kiro.voice.local.SpeechMode
import app.kiro.voice.local.SpeechModels
import app.kiro.wake.WakeFix
import app.kiro.wake.WakeMode
import app.kiro.wake.WakeState
import app.kiro.wake.WakeThreshold
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** The texts of the voice, speech-model and wake layers follow the app language when they are read (0.9.12). German is the old text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceTextsTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun `German is the text it was before`() {
        assertEquals("Kiro denkt nach …", LiveStatusText.of(Phase.THINKING))
        assertEquals("Live-Gespräch beendet", LiveStatusText.ENDED)
        assertEquals("Entsperren, um mit Kiro zu reden", VoiceNotifications.UNLOCK_TEXT)
        assertEquals(listOf("Beenden"), listOf(ServiceAction.END).map { it.label })
        assertEquals("Nochmal versuchen", WakeFix.RETRY.label)
        assertEquals("Nur beim Laden", WakeMode.CHARGING.label)
        assertEquals(listOf("niedrig", "mittel", "hoch"), WakeThreshold.entries.map { it.label })
        assertEquals("Lokal (Whisper/Parakeet)", SpeechMode.LOCAL.label)
        assertEquals("Android", SpeechMode.ANDROID.label)
        assertEquals("Parakeet v3 (Standard)", SpeechModels.PARAKEET_V3.label)
        assertEquals("OpenAI Whisper, der kleinste Download. Merklich ungenauer bei Eigennamen und langen Sätzen.", SpeechModels.WHISPER_BASE.note)
        assertEquals("1,2 GB", SpeechModels.sizeText(1_234_000_000))
        assertEquals("671 MB", SpeechModels.sizeText(SpeechModels.PARAKEET_V3.totalBytes))
    }

    @Test fun `English and Spanish are read when asked, not when the object was made`() {
        Lang.set(AppLanguage.ENGLISH)
        assertEquals("Kiro is thinking …", LiveStatusText.of(Phase.THINKING))
        assertEquals(listOf("Pause", "Off"), VoiceNoticeModel.of(false, WakeState.LISTENING)!!.actions.map { it.label })
        assertEquals("Try again", WakeFix.RETRY.label)
        assertEquals("Local (Whisper/Parakeet)", SpeechMode.LOCAL.label)
        assertEquals("Parakeet v3 (default)", SpeechModels.PARAKEET_V3.label)
        assertEquals("1.2 GB", SpeechModels.sizeText(1_234_000_000))

        Lang.set(AppLanguage.SPANISH)
        assertEquals("Kiro está pensando …", LiveStatusText.of(Phase.THINKING))
        assertEquals(listOf("Pausa", "Apagar"), VoiceNoticeModel.of(false, WakeState.LISTENING)!!.actions.map { it.label })
        assertEquals("Reintentar", WakeFix.RETRY.label)
        assertEquals(listOf("bajo", "medio", "alto"), WakeThreshold.entries.map { it.label })
        assertEquals("Parakeet v3 (predeterminado)", SpeechModels.PARAKEET_V3.label)
        assertEquals("1,2 GB", SpeechModels.sizeText(1_234_000_000))
        assertEquals("Android", SpeechMode.ANDROID.label)
    }

    @Test fun `the notification channels and the shortcut are rebuilt in the new language`() {
        VoiceChannels.create(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        assertEquals("Sprache", nm.getNotificationChannel(VoiceChannels.SERVICE)!!.name.toString())

        Lang.set(AppLanguage.ENGLISH)
        VoiceChannels.create(ctx)
        TalkIntent.publishShortcut(ctx)
        assertEquals("Voice", nm.getNotificationChannel(VoiceChannels.SERVICE)!!.name.toString())
        assertEquals("Live conversation", nm.getNotificationChannel(VoiceChannels.LIVE)!!.name.toString())
        assertEquals("Talk to Kiro", ShortcutManagerCompat.getDynamicShortcuts(ctx).single { it.id == "talk" }.longLabel.toString())

        Lang.set(AppLanguage.SPANISH)
        TalkIntent.publishShortcut(ctx)
        assertEquals("Hablar con Kiro", ShortcutManagerCompat.getDynamicShortcuts(ctx).single { it.id == "talk" }.longLabel.toString())
    }

    @Test fun `the voice fallbacks speak the app language`() {
        Lang.set(AppLanguage.ENGLISH)
        assertEquals("Reading aloud took too long", Lang.s(app.kiro.R.string.voice_error_read_aloud_slow))
        val e = VoiceTurnTrace { 0L }.timing().line()
        assertEquals("Recognize – · Send – · 1st token – · Sentence→TTS – · 1st sound – · total –", e)
        Lang.set(AppLanguage.GERMAN)
        assertEquals("Erkennen – · Senden – · 1. Token – · Satz→TTS – · 1. Ton – · gesamt –", VoiceTurnTrace { 0L }.timing().line())
        assertEquals(Locale("de").language, Lang.locale().language)
    }
}
