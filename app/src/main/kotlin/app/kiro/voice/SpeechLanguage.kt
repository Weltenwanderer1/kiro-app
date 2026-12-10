package app.kiro.voice

import app.kiro.i18n.AppLanguage
import app.kiro.i18n.Lang

/**
 * Which language the speech recognizers are asked for: the one the app is shown in (0.9.12). German stays what it was before
 * (Austria first, then Germany). Pure mapping, no Android: [OnDeviceListener] and the local Whisper config read it.
 */
object SpeechLanguage {
    /** The language texts are shown in; [AppLanguage.SYSTEM] never comes out of [Lang.effective]. */
    private fun of(language: AppLanguage): AppLanguage = if (language == AppLanguage.SYSTEM) AppLanguage.GERMAN else language

    /** BCP-47 tags for Android's `EXTRA_LANGUAGE`, in the order they are tried (the first one the on-device pack knows wins). */
    fun recognizerTags(language: AppLanguage = Lang.effective()): List<String> = when (of(language)) {
        AppLanguage.ENGLISH -> listOf("en-US", "en-GB")
        AppLanguage.SPANISH -> listOf("es-ES", "es-US")
        else -> listOf("de-AT", "de-DE")
    }

    /** Language code Whisper wants (`language` of its config); also the prefix of the on-device language packs. */
    fun code(language: AppLanguage = Lang.effective()): String = when (of(language)) {
        AppLanguage.ENGLISH -> "en"
        AppLanguage.SPANISH -> "es"
        else -> "de"
    }
}
