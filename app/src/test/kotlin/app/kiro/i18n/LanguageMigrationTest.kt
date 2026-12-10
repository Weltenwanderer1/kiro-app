package app.kiro.i18n

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kiro.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.9.12 first start with the language setting: installs that existed before stay German (nothing changes for them), a fresh
 * install follows the phone, and a phone language the app does not have (French) gets English.
 */
@RunWith(RobolectricTestRunner::class)
// A bare Application: the real one starts the whole app (and writes settings in the background), which would race with the
// fresh preferences this test needs.
@Config(sdk = [34], application = android.app.Application::class)
class LanguageMigrationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences("kiro_settings", Context.MODE_PRIVATE)

    @Before fun clean() {
        system = FakeSystemLocales()
        prefs.edit().clear().commit()
    }

    @After fun back() {
        // Not Lang.reset(): plain JVM tests that run later in the same process still use the language layer.
        prefs.edit().clear().commit()
        Lang.init(context, updatedInstall = true, system = null)
    }

    /** The phone's per-app language setting, kept in memory: a second start of the app finds what the first one left. */
    private class FakeSystemLocales : SystemLocales {
        var value = AppLanguage.SYSTEM
        override fun get() = value
        override fun set(language: AppLanguage) { value = language }
    }

    private var system = FakeSystemLocales()

    private fun start(updated: Boolean) = Lang.init(context, updatedInstall = updated, system = system)

    @Test fun `an update from 0_9_11 with settings of its own starts in German`() {
        // What 0.9.11 left behind: settings, but no app_language.
        prefs.edit().putString("server_url", "https://example.org").putBoolean("wake_enabled", true).commit()
        start(updated = true)
        assertEquals(AppLanguage.GERMAN, Lang.current)
        assertEquals("de", prefs.getString(Lang.KEY_LANGUAGE, null))
        assertEquals("App-Sprache", Lang.s(R.string.language_title))
    }

    @Test fun `an update with an empty settings file is German as well`() {
        start(updated = true)
        assertEquals(AppLanguage.GERMAN, Lang.current)
    }

    @Test fun `settings without the package manager hint count as an update`() {
        prefs.edit().putString("server_url", "https://example.org").commit()
        start(updated = false)
        assertEquals(AppLanguage.GERMAN, Lang.current)
    }

    @Test @Config(qualifiers = "es") fun `a fresh install on a Spanish phone shows Spanish`() {
        start(updated = false)
        assertEquals(AppLanguage.SYSTEM, Lang.current)
        assertEquals(AppLanguage.SPANISH, Lang.effective())
        assertEquals("Idioma de la app", Lang.s(R.string.language_title))
    }

    @Test @Config(qualifiers = "en") fun `a fresh install on an English phone shows English`() {
        start(updated = false)
        assertEquals(AppLanguage.ENGLISH, Lang.effective())
        assertEquals("App language", Lang.s(R.string.language_title))
    }

    @Test @Config(qualifiers = "fr") fun `a fresh install on a French phone falls back to English`() {
        start(updated = false)
        assertEquals(AppLanguage.SYSTEM, Lang.current)
        assertEquals(AppLanguage.ENGLISH, Lang.effective())
        assertEquals("App language", Lang.s(R.string.language_title))
    }

    @Test @Config(qualifiers = "es") fun `an update on a Spanish phone still starts in German`() {
        start(updated = true)
        assertEquals(AppLanguage.GERMAN, Lang.current)
        assertEquals("App-Sprache", Lang.s(R.string.language_title))
    }

    @Test fun `the migration runs once and never overwrites a choice`() {
        start(updated = true)
        Lang.set(AppLanguage.SPANISH)
        start(updated = true) // the next start of the app
        assertEquals(AppLanguage.SPANISH, Lang.current)
        Lang.set(AppLanguage.SYSTEM)
        start(updated = true)
        assertEquals("choosing the system default is a choice, too", AppLanguage.SYSTEM, Lang.current)
    }

    @Test fun `the initial language rule`() {
        assertEquals(AppLanguage.GERMAN, Lang.initialLanguage(prefsWereEmpty = true, updatedInstall = true))
        assertEquals(AppLanguage.GERMAN, Lang.initialLanguage(prefsWereEmpty = false, updatedInstall = false))
        assertEquals(AppLanguage.SYSTEM, Lang.initialLanguage(prefsWereEmpty = true, updatedInstall = false))
    }

    @Test fun `unsupported and supported system languages resolve as the spec says`() {
        val fr = java.util.Locale.FRENCH
        assertEquals(AppLanguage.ENGLISH, AppLanguage.resolveSystem(listOf(fr)))
        assertEquals(AppLanguage.SPANISH, AppLanguage.resolveSystem(listOf(fr, java.util.Locale("es", "MX"), java.util.Locale.GERMAN)))
        assertEquals(AppLanguage.GERMAN, AppLanguage.resolveSystem(listOf(java.util.Locale("de", "AT"))))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.resolveSystem(emptyList()))
        assertFalse(AppLanguage.ofTag("fr") != null)
        assertTrue(AppLanguage.ofTag("es_MX") == AppLanguage.SPANISH)
    }
}
