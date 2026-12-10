package app.kiro.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The first start of 0.10 (see [SettingsMigration]): an install that existed keeps everything it had, written down once; a
 * fresh install has nothing built in. A bare Application so nothing else writes into the preferences while a test runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SettingsMigrationTest {
    private val legacy = "http://100.64.0.1:9120"
    private lateinit var prefs: SharedPreferences

    @Before fun clean() {
        prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("migration_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    /** What 0.9.12 left on a phone that had been signed in: the server and the user stored, push and the agents never written. */
    private fun from0912(extra: SharedPreferences.Editor.() -> Unit = {}) {
        prefs.edit().putString("server_url", legacy).putString("username", "Alex").putString("app_language", "de").putBoolean("app_language_migrated", true)
            .putBoolean("wake_enabled", true).putString("wake_mode", "always").putString("selected_contact", "willie").apply(extra).commit()
    }

    @Test fun `a fresh install has no server, push off, every agent`() {
        val s = Settings(prefs, legacyServer = legacy, hadSession = false)
        assertEquals("", s.serverUrl)
        assertFalse(s.pushEnabled)
        assertTrue(s.agentsAll)
        assertEquals("", s.pushTopic)
        assertEquals("", s.pushActionTopic)
        assertEquals("", s.ntfyUrl)
        assertEquals("Kiro", s.assistantName)
    }

    @Test fun `the language layer's own keys do not make a fresh install look old`() {
        prefs.edit().putString("app_language", "system").putBoolean("app_language_migrated", true).putString("app_language_mirrored", "system").commit()
        val s = Settings(prefs, legacyServer = legacy, hadSession = false)
        assertEquals("a fresh install must not inherit the legacy server", "", s.serverUrl)
        assertFalse(s.pushEnabled)
    }

    @Test fun `an upgrade from 0_9_12 keeps the server, the user and everything stored`() {
        from0912()
        val s = Settings(prefs, legacyServer = legacy, hadSession = true)
        assertEquals(legacy, s.serverUrl)
        assertEquals("Alex", s.username)
        assertEquals("willie", s.selectedContact)
        assertTrue(s.wakeEnabled)
    }

    @Test fun `an upgrade writes down push as it was - on, port 2586, topics kiro and kiro-act, no ntfy url`() {
        from0912()
        val s = Settings(prefs, legacyServer = legacy, hadSession = true)
        assertTrue(s.pushEnabled)
        assertEquals(2586, s.pushPort)
        assertEquals("kiro", s.pushTopic)
        assertEquals("kiro-act", s.pushActionTopic)
        assertEquals("", s.ntfyUrl)
    }

    @Test fun `an upgrade keeps exactly the three agents until the owner asks for more`() {
        from0912()
        val s = Settings(prefs, legacyServer = legacy, hadSession = true)
        assertFalse(s.agentsAll)
        assertEquals("Kiro", s.assistantName)
    }

    @Test fun `values the owner had changed are never touched`() {
        from0912 { putBoolean("push_enabled", false).putInt("push_port", 2600).putString("server_url", "https://my-server.example.ts.net") }
        val s = Settings(prefs, legacyServer = legacy, hadSession = true)
        assertFalse(s.pushEnabled)
        assertEquals(2600, s.pushPort)
        assertEquals("https://my-server.example.ts.net", s.serverUrl)
    }

    @Test fun `an upgraded install that never stored its server gets the legacy one from the build`() {
        // The old built-in default: nothing in the settings, but a signed-in session of the earlier version.
        prefs.edit().putString("app_language", "de").putBoolean("app_language_migrated", true).commit()
        val s = Settings(prefs, legacyServer = legacy, hadSession = true)
        assertEquals(legacy, s.serverUrl)
        assertTrue(s.pushEnabled)
    }

    @Test fun `a build without a legacy server shows the setup screen for such an install`() {
        prefs.edit().putString("app_language", "de").putBoolean("app_language_migrated", true).commit()
        val s = Settings(prefs, legacyServer = "", hadSession = true)
        assertEquals("", s.serverUrl)
    }

    @Test fun `the migration runs once - later changes and a later legacy value are respected`() {
        from0912()
        Settings(prefs, legacyServer = legacy, hadSession = true).also {
            it.pushEnabled = false
            it.agentsAll = true
            it.serverUrl = "https://other.example.ts.net"
        }
        val again = Settings(prefs, legacyServer = "http://100.64.0.9:9120", hadSession = true)
        assertFalse(again.pushEnabled)
        assertTrue(again.agentsAll)
        assertEquals("https://other.example.ts.net", again.serverUrl)
        assertEquals(SettingsMigration.SCHEMA, prefs.getInt(SettingsMigration.KEY_SCHEMA, 0))
    }

    @Test fun `topics and the ntfy url are cleaned when they are stored`() {
        val s = Settings(prefs, legacyServer = "", hadSession = false)
        s.pushTopic = " my-topic "
        s.pushActionTopic = "bad topic!"
        s.ntfyUrl = "  https://ntfy.example.org/base  "
        assertEquals("my-topic", s.pushTopic)
        assertEquals("", s.pushActionTopic)
        assertEquals("https://ntfy.example.org/base", s.ntfyUrl)
        s.assistantName = "   "
        assertEquals("Kiro", s.assistantName)
        s.assistantName = "  Nova   Prime "
        assertEquals("Nova Prime", s.assistantName)
        s.assistantName = "x".repeat(60)
        assertEquals(24, s.assistantName.length)
    }
}
