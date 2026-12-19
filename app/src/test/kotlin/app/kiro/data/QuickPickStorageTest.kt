package app.kiro.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import app.kiro.protocol.ChatOffer
import app.kiro.protocol.ModelOption
import app.kiro.protocol.ModelSelection
import app.kiro.protocol.QuickPicker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.13 storage: the quick picker's state and "Offer in chat" are kept per server (server 1 the plain key, server n `@<n>`), and the
 * first start of 0.13 marks only the servers that existed before the update.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class QuickPickStorageTest {
    private lateinit var prefs: SharedPreferences

    @Before fun clean() {
        prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("quick_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @Test fun `servers that existed before the update are pending, a server added later and a fresh install offer everything`() {
        // A 0.12 install with two servers.
        prefs.edit().putInt(SettingsMigration.KEY_SCHEMA, 2).putString(Settings.KEY_SERVER_IDS, "1,2").putString(Settings.KEY_ACTIVE, "1").putInt(Settings.KEY_SEQ, 2)
            .putString("server_url", "http://100.64.0.1:9120").putString("server_url@2", "http://100.64.0.2:9120").commit()
        val s = Settings(prefs, hadSession = true)
        assertEquals(ChatOffer.Base.PENDING, ChatOffer.load(s.server("1")).base)
        assertEquals(ChatOffer.Base.PENDING, ChatOffer.load(s.server("2")).base)
        assertEquals(SettingsMigration.SCHEMA, prefs.getInt(SettingsMigration.KEY_SCHEMA, 0))

        assertTrue(s.addServer(s.nextServerId(), "http://100.64.0.3:9120", "Andreas"))
        assertEquals(ChatOffer.Base.ALL, ChatOffer.load(s.server("3")).base)
        // The migration runs once: a later start does not mark the new server.
        Settings(prefs, hadSession = true)
        assertEquals(ChatOffer.Base.ALL, ChatOffer.load(s.server("3")).base)
    }

    @Test fun `a fresh install marks nothing`() {
        val s = Settings(prefs, hadSession = false)
        assertTrue(s.serverIds().isEmpty())
        assertTrue(s.addServer(s.nextServerId(), "http://100.64.0.1:9120", "Alex"))
        assertEquals(ChatOffer.Base.ALL, ChatOffer.load(s.server("1")).base)
        assertNull(prefs.getString(ChatOffer.KEY, null))
    }

    @Test fun `recent models, recommendation state and the offer of one server never show on another and go with its removal`() {
        val s = Settings(prefs, hadSession = false)
        assertTrue(s.addServer("1", "http://100.64.0.1:9120", "Alex"))
        assertTrue(s.addServer("2", "http://100.64.0.2:9120", "Andreas"))
        val one = QuickPicker("default", s.server("1"))
        val two = QuickPicker("default", s.server("2"))
        one.recordTurn(ModelSelection("mistral-large-4", "mistral", null), null)
        two.recordTurn(ModelSelection("claude-sonnet-5-5[1m]", "claude-subscription-directsdk-experimental", null), null)
        ChatOffer.save(s.server("2"), ChatOffer.DEFAULT.with("openrouter", false))

        assertEquals(listOf(ModelOption("mistral", "mistral-large-4")), one.recents())
        assertEquals(listOf(ModelOption("claude-subscription-directsdk-experimental", "claude-sonnet-5-5[1m]")), two.recents())
        assertTrue(prefs.contains("quick_recent_default") && prefs.contains("quick_recent_default@2") && prefs.contains("chat_offer@2"))
        assertTrue(ChatOffer.load(s.server("1")).allows("openrouter"))
        assertFalse(ChatOffer.load(s.server("2")).allows("openrouter"))

        s.removeServer("2")
        assertFalse(prefs.contains("quick_recent_default@2") || prefs.contains("chat_offer@2"))
        assertEquals(listOf(ModelOption("mistral", "mistral-large-4")), one.recents())
        s.removeServer("1")
        assertFalse(prefs.contains("quick_recent_default"))
    }
}
