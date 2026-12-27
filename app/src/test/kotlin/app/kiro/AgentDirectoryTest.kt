package app.kiro

import androidx.compose.ui.graphics.Color
import app.kiro.protocol.ServerProfile
import app.kiro.protocol.ServerProfiles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The agent list rule (0.10): known profiles keep their look, unknown ones get name, colour and letter from the server's row. */
class AgentDirectoryTest {
    @After fun reset() = Contacts.install(Contacts.LEGACY)

    private fun row(name: String, display: String = "", description: String = "", default: Boolean = name == "default") =
        ServerProfile(name, isDefault = default, displayName = display, description = description)

    @Test fun `the three known profiles keep their name, tagline and colour`() {
        val c = AgentDirectory.contacts(listOf(row("default"), row("willie"), row("batman")), "Kiro", showAll = true)
        assertEquals(listOf("Kiro", "Willie", "Batman"), c.map { it.name })
        assertEquals(listOf(Color(0xFF1D9BF0), Color(0xFF00BA7C), Color(0xFFFFD400)), c.map { it.color })
        assertEquals(listOf(R.string.sys_contact_tagline_default, R.string.sys_contact_tagline_willie, R.string.sys_contact_tagline_batman), c.map { it.taglineRes })
        assertEquals(listOf("K", "W", "B"), c.map { it.initial })
    }

    @Test fun `known profiles ignore what the server calls them`() {
        val c = AgentDirectory.contacts(listOf(row("default", display = "Boss"), row("willie", display = "Someone Else")), "Kiro", showAll = true)
        assertEquals(listOf("Kiro", "Willie"), c.map { it.name })
    }

    @Test fun `an unknown profile is named by the server, coloured from the palette, with its first letter as avatar`() {
        val c = AgentDirectory.contacts(listOf(row("default"), row("gardener", display = "Garden Helper", description = "Plants and weather")), "Kiro", showAll = true)
        val g = c.single { it.profile == "gardener" }
        assertEquals("Garden Helper", g.name)
        assertEquals("G", g.initial)
        assertEquals("Plants and weather", g.tagline)
        assertTrue(g.color in AgentDirectory.PALETTE)
    }

    @Test fun `without a display name the profile name is shown, capitalised`() {
        val g = AgentDirectory.contacts(listOf(row("default"), row("gardener")), "Kiro", showAll = true).last()
        assertEquals("Gardener", g.name)
        assertEquals("G", g.initial)
        assertEquals("", g.tagline)
    }

    @Test fun `the colour of a name is always the same and spreads over the palette`() {
        val names = listOf("a", "b", "c", "d", "e", "f", "gardener", "pixel", "forge", "sentinel", "voice")
        for (n in names) assertEquals(AgentDirectory.colorFor(n), AgentDirectory.colorFor(n))
        assertTrue("more than one colour in use", names.map { AgentDirectory.colorFor(it) }.toSet().size > 2)
    }

    @Test fun `the default agent is first whatever the order of the server and carries the assistant name`() {
        val c = AgentDirectory.contacts(listOf(row("batman"), row("default"), row("zed")), "Nova", showAll = true)
        assertEquals(listOf("default", "batman", "zed"), c.map { it.profile })
        assertEquals("Nova", c.first().name)
    }

    @Test fun `nothing known yet gives just the default agent`() {
        val c = AgentDirectory.contacts(emptyList(), "Kiro", showAll = true)
        assertEquals(listOf("default"), c.map { it.profile })
    }

    @Test fun `with the switch off an upgraded install keeps exactly its three agents whatever the server lists`() {
        val server = listOf(row("default"), row("willie"), row("batman"), row("forge"), row("pixel"))
        val c = AgentDirectory.contacts(server, "Kiro", showAll = false)
        assertEquals(listOf("default", "willie", "batman"), c.map { it.profile })
        assertEquals(AgentDirectory.legacyContacts("Kiro"), c)
        assertEquals(Contacts.LEGACY, c)
    }

    @Test fun `the offline fallback is the cached copy of the last answer`() {
        val answer = listOf(row("default"), row("gardener", display = "Gardener"))
        val cached = ServerProfiles.decode(ServerProfiles.encode(answer))
        val offline = AgentDirectory.contacts(cached, "Kiro", showAll = true)
        assertEquals(AgentDirectory.contacts(answer, "Kiro", showAll = true), offline)
        assertEquals(listOf("default", "gardener"), offline.map { it.profile })
    }

    @Test fun `the list the app uses can be replaced and an empty one is ignored`() {
        Contacts.install(AgentDirectory.contacts(listOf(row("default"), row("gardener")), "Kiro", true))
        assertEquals(listOf("default", "gardener"), Contacts.all.map { it.profile })
        Contacts.install(emptyList())
        assertEquals(listOf("default", "gardener"), Contacts.all.map { it.profile })
        // An agent the server dropped falls back to the default, never a crash.
        assertEquals("default", Contacts.byProfile("willie").profile)
        assertEquals("default", Contacts.sanitize("willie"))
        assertEquals("gardener", Contacts.sanitize("gardener"))
    }

    @Test fun `assistant name is trimmed, collapsed and capped`() {
        assertEquals("Kiro", AgentDirectory.cleanAssistantName(null))
        assertEquals("Kiro", AgentDirectory.cleanAssistantName("  "))
        assertEquals("Nova Prime", AgentDirectory.cleanAssistantName("  Nova    Prime "))
        assertEquals(24, AgentDirectory.cleanAssistantName("n".repeat(100)).length)
    }

    // ---- 0.14.4: the server names its own assistant ----

    @Test fun `the default agent takes the name the server stored, not the machine name the gateway falls back to`() {
        val named = listOf(row("default", display = "Buddy"))
        val said = AgentDirectory.defaultAgentName(named)
        assertEquals("Buddy", AgentDirectory.contacts(named, said.ifBlank { "Kiro" }, showAll = true).first().name)
        // No own name on the server: the gateway fills in the machine name and the app keeps its own.
        assertEquals("", AgentDirectory.defaultAgentName(listOf(row("default", display = ""))))
        assertEquals("Kiro", AgentDirectory.contacts(listOf(row("default")), "Kiro", showAll = true).first().name)
        assertEquals("", AgentDirectory.defaultAgentName(listOf(row("sonstiges", display = "X"))))
    }
}
