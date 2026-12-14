package app.kiro.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The server list and the per-server preferences (0.11), without the app around them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ServersSettingsTest {
    private lateinit var settings: Settings
    private val prefs get() = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("kiro_settings", Context.MODE_PRIVATE)

    @Before fun setUp() {
        prefs.edit().clear().commit()
        settings = Settings(prefs, hadSession = false)
    }

    @Test fun `a fresh install has no server and a first sign-in makes it number 1`() {
        assertEquals(emptyList<String>(), settings.serverIds())
        settings.serverUrl = "http://100.64.0.1:8642"
        settings.username = "alex"
        assertEquals(listOf("1"), settings.serverIds())
        assertEquals("1", settings.activeId)
        assertFalse("a new server has phone actions off", settings.server("1").actionsEnabled)
        assertNull("and not the own update source", settings.updatesServerId)
        assertEquals("100.64.0.1", settings.server("1").label)
    }

    @Test fun `every value of a server is its own - nothing leaks to the other`() {
        assertTrue(settings.addServer("1", "http://100.64.0.1:8642", "alex"))
        assertTrue(settings.addServer("2", "http://100.64.0.2:8642", "bea"))
        settings.server("1").apply { pushEnabled = true; pushTopic = "one"; agentsAll = false; selectedContact = "willie"; setLastSession("willie", "s-1"); liveModel = "p|m1"; liveEffort = "high" }
        settings.server("2").apply { pushEnabled = false; pushTopic = "two"; agentsAll = true; selectedContact = "forge"; setLastSession("willie", "s-2"); liveModel = "p|m2" }
        assertEquals("one", settings.server("1").pushTopic)
        assertEquals("two", settings.server("2").pushTopic)
        assertTrue(settings.server("1").pushEnabled)
        assertFalse(settings.server("2").pushEnabled)
        assertFalse(settings.server("1").agentsAll)
        assertTrue(settings.server("2").agentsAll)
        assertEquals("s-1", settings.server("1").lastSession("willie"))
        assertEquals("s-2", settings.server("2").lastSession("willie"))
        assertEquals("p|m1", settings.server("1").liveModel)
        assertEquals("p|m2", settings.server("2").liveModel)
        assertEquals("high", settings.server("1").liveEffort)
        // The active one is what the old accessors show.
        assertEquals("one", settings.pushTopic)
        settings.setActive("2")
        assertEquals("two", settings.pushTopic)
        assertEquals("forge", settings.selectedContact)
        assertEquals("http://100.64.0.2:8642", settings.serverUrl)
        // The first server keeps the key names of 0.10.
        assertEquals("one", prefs.getString("push_topic", null))
        assertEquals("two", prefs.getString("push_topic@2", null))
    }

    @Test fun `at most five servers`() {
        for (i in 1..5) assertTrue(settings.addServer(settings.nextServerId(), "http://100.64.0.$i:8642", "u$i"))
        assertEquals(listOf("1", "2", "3", "4", "5"), settings.serverIds())
        assertFalse(settings.addServer(settings.nextServerId(), "http://100.64.0.9:8642", "u9"))
        assertEquals(5, settings.serverIds().size)
    }

    @Test fun `only one server has the own update source`() {
        settings.addServer("1", "http://100.64.0.1:8642", "a"); settings.addServer("2", "http://100.64.0.2:8642", "b")
        settings.setUpdatesFrom("1", true)
        settings.setUpdatesFrom("2", true)
        assertEquals("2", settings.updatesServerId)
        assertFalse(settings.serverInfo("1").updates)
        assertTrue(settings.serverInfo("2").updates)
        assertEquals("http://100.64.0.2:8642", settings.updatesServerUrl)
        settings.setUpdatesFrom("1", false) // switching off one that has nothing changes nothing
        assertEquals("2", settings.updatesServerId)
        settings.removeServer("2")
        assertNull("it goes with the server", settings.updatesServerId)
    }

    @Test fun `removing a server wipes its keys only and moves the active one on`() {
        settings.addServer("1", "http://100.64.0.1:8642", "a"); settings.addServer("2", "http://100.64.0.2:8642", "b"); settings.addServer("3", "http://100.64.0.3:8642", "c")
        settings.server("1").pushTopic = "one"; settings.server("2").pushTopic = "two"; settings.server("3").pushTopic = "three"
        settings.server("2").setLastSession("default", "s-2"); settings.server("3").setLastSession("default", "s-3")
        settings.setActive("2")
        settings.removeServer("2")
        assertEquals(listOf("1", "3"), settings.serverIds())
        assertEquals("the next one is active", "1", settings.activeId)
        assertTrue(prefs.all.keys.none { it.endsWith("@2") })
        assertEquals("one", settings.server("1").pushTopic)
        assertEquals("three", settings.server("3").pushTopic)
        assertEquals("s-3", settings.server("3").lastSession("default"))
        // Removing the first server takes the 0.10 key names with it, not the others'.
        settings.removeServer("1")
        assertNull(prefs.getString("server_url", null))
        assertNull(prefs.getString("push_topic", null))
        assertEquals("three", settings.server("3").pushTopic)
        assertEquals("3", settings.activeId)
        settings.removeServer("3")
        assertEquals(emptyList<String>(), settings.serverIds())
        assertEquals("ids are never used twice: after 1, 2 and 3 comes 4", "4", settings.nextServerId())
    }

    @Test fun `the server of a migrated 0_10 setup is 1 and its id is not handed out again after its removal`() {
        prefs.edit().clear().putString("server_url", "http://100.64.0.1:8642").putString("username", "a").commit()
        settings = Settings(prefs, hadSession = true)
        assertEquals(listOf("1"), settings.serverIds())
        assertEquals("2", settings.nextServerId())
        settings.removeServer("1")
        assertEquals(emptyList<String>(), settings.serverIds())
        assertEquals("the migrated server's number is gone for good", "2", settings.nextServerId())
    }

    @Test fun `a fresh install starts at 1 and the counter survives the removal of the only server`() {
        assertEquals("1", settings.nextServerId())
        assertTrue(settings.addServer("1", "http://100.64.0.1:8642", "a"))
        settings.removeServer("1")
        assertEquals("2", settings.nextServerId())
    }

    @Test fun `a label defaults to the host and can be set`() {
        settings.addServer("1", "http://100.64.0.1:8642", "a")
        assertEquals("100.64.0.1", settings.server("1").label)
        settings.server("1").label = "  Home  "
        assertEquals("Home", settings.server("1").label)
        assertEquals("Home", settings.serverInfo("1").label)
    }

    @Test fun `ids and names for storage - the first server keeps the old names`() {
        assertEquals("outbox.bin", ServerIds.name("outbox", "1", ".bin"))
        assertEquals("outbox-2.bin", ServerIds.name("outbox", "2", ".bin"))
        assertEquals("kiro_session", ServerIds.name("kiro_session", "1"))
        assertEquals("kiro_session-3", ServerIds.name("kiro_session", "3"))
        assertEquals("server_url", ServerIds.key("server_url", "1"))
        assertEquals("server_url@4", ServerIds.key("server_url", "4"))
        assertTrue(ServerIds.valid("5") && !ServerIds.valid("") && !ServerIds.valid("0") && !ServerIds.valid("x") && !ServerIds.valid(null))
    }
}
