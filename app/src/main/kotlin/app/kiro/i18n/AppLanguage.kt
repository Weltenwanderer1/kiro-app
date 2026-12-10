package app.kiro.i18n

import java.util.Locale

/**
 * The languages the app is translated into (0.9.12). [SYSTEM] follows the phone: a supported language is used, anything else
 * (French, ...) falls back to English, which is the default of `res/values`.
 */
enum class AppLanguage(val code: String, val tag: String?) {
    SYSTEM("system", null),
    ENGLISH("en", "en"),
    GERMAN("de", "de"),
    SPANISH("es", "es");

    /** The locale this language forces; null for [SYSTEM]. */
    val locale: Locale? get() = tag?.let { Locale.forLanguageTag(it) }

    companion object {
        /** Stored value (`system`, `en`, `de`, `es`) to language; unknown or missing = [SYSTEM]. */
        fun of(code: String?): AppLanguage = entries.firstOrNull { it.code == code } ?: SYSTEM

        /** A BCP-47 tag or language code (`de`, `de-AT`, `es_MX`) to the supported language it belongs to; null if none. */
        fun ofTag(tag: String?): AppLanguage? {
            val lang = tag?.trim()?.takeIf { it.isNotEmpty() }?.let { Locale.forLanguageTag(it.replace('_', '-')).language } ?: return null
            return entries.firstOrNull { it.tag == lang }
        }

        /** The supported language a system locale list starts with (first supported entry), else English. */
        fun resolveSystem(locales: List<Locale>): AppLanguage =
            locales.firstNotNullOfOrNull { ofTag(it.toLanguageTag()) } ?: ENGLISH
    }
}
