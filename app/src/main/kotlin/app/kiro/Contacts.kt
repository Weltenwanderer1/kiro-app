package app.kiro

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import app.kiro.i18n.Lang
import app.kiro.protocol.ServerProfile

/** One agent the user talks to; each is a Hermes profile with its own history. */
data class Contact(
    val profile: String,
    val name: String,
    /** The short role line of an agent the app knows by name, from the resources (0 = none; then [description] is used). */
    @StringRes val taglineRes: Int,
    val color: Color,
    /** The server's own one-line description of an agent the app does not know by name. */
    val description: String = "",
) {
    val initial: String get() = name.take(1)

    /** The short role line, in the chosen language (resolved when it is read). */
    val tagline: String get() = if (taglineRes != 0) Lang.s(taglineRes) else description
}

/**
 * The agents of the app. Until 0.9.12 this was a fixed list of three; since 0.10 it is what the server lists (`profiles.list`,
 * see [AgentDirectory]), kept as the app's current list. It starts as the old three, so a plain unit test still sees them; the
 * container installs the real list at start and whenever the server's answer changes it.
 */
object Contacts {
    /** What an install before 0.10 had (and keeps until its owner asks for more): Kiro, Willie, Batman. */
    val LEGACY: List<Contact> = AgentDirectory.legacyContacts(AgentDirectory.DEFAULT_ASSISTANT_NAME)

    private var list by mutableStateOf(LEGACY)

    /** The current agents, the default agent first. Never empty. Reading it inside a composable follows later changes. */
    val all: List<Contact> get() = list

    /** Replaces the list (main thread: the UI reads it as Compose state). An empty list is ignored. */
    fun install(contacts: List<Contact>) {
        if (contacts.isNotEmpty() && contacts != list) list = contacts
    }

    /** Profile name from an Intent extra: null stays null (no request), anything unknown falls back to the default agent. */
    fun sanitize(profile: String?): String? =
        if (profile == null) null else all.firstOrNull { it.profile == profile }?.profile ?: all.first().profile

    fun byProfile(profile: String): Contact = all.firstOrNull { it.profile == profile } ?: all.first()
}

/** Who the agents are and how they look: the three the app knows by name, and the rule for all others. Pure. */
object AgentDirectory {
    /** The profile names of an install before 0.10, in their order. */
    val LEGACY_PROFILES = listOf("default", "willie", "batman")

    private data class Known(val name: String?, @StringRes val tagline: Int, val color: Color)

    private val known = mapOf(
        "default" to Known(null, R.string.sys_contact_tagline_default, Color(0xFF1D9BF0)),
        "willie" to Known("Willie", R.string.sys_contact_tagline_willie, Color(0xFF00BA7C)),
        "batman" to Known("Batman", R.string.sys_contact_tagline_batman, Color(0xFFFFD400)),
    )

    /** Avatar colours for the agents the app does not know: X's own accent set (blue, yellow, pink, purple, orange, green). */
    val PALETTE = listOf(Color(0xFF1D9BF0), Color(0xFFFFD400), Color(0xFFF91880), Color(0xFF7856FF), Color(0xFFFF7A00), Color(0xFF00BA7C))

    const val DEFAULT_ASSISTANT_NAME = "Kiro"
    private const val MAX_NAME = 24

    fun cleanAssistantName(input: String?): String =
        input?.trim()?.replace(Regex("\\s+"), " ")?.take(MAX_NAME)?.takeIf { it.isNotBlank() } ?: DEFAULT_ASSISTANT_NAME

    /** The old three, exactly as before (the default agent carries [assistantName]). */
    fun legacyContacts(assistantName: String): List<Contact> =
        LEGACY_PROFILES.map { p -> contact(ServerProfile(p, isDefault = p == "default"), assistantName) }

    /** A stable colour for an agent by name: the same name gets the same colour on every phone. */
    fun colorFor(profile: String): Color = PALETTE[profile.fold(0) { h, c -> (h * 31 + c.code) and 0x7fffffff } % PALETTE.size]

    /**
     * The server's own name for the default agent, when the server has one. The gateway fills `display_name` with the machine's
     * name when the profile sets none (`display_name_from_machine`); that is not the agent's name, so only a stored one counts.
     * Empty means "the server named nothing" and the app keeps its own name (Settings.assistantName).
     */
    fun defaultAgentName(server: List<ServerProfile>): String =
        server.firstOrNull { it.isDefault || it.name == "default" }?.displayName?.trim().orEmpty()

    /** The app's view of one profile: a known agent keeps its name, tagline and colour; any other one gets them from the server. */
    fun contact(p: ServerProfile, assistantName: String): Contact {
        val k = known[p.name]
        val name = when {
            p.isDefault || p.name == "default" -> assistantName
            k?.name != null -> k.name
            p.displayName.isNotBlank() -> p.displayName
            else -> p.name.replaceFirstChar { it.uppercase() }
        }
        return if (k != null) Contact(p.name, name, k.tagline, k.color) else Contact(p.name, name, 0, colorFor(p.name), p.description)
    }

    /**
     * The agent list: what the server listed ([server], or its cached copy; empty while nothing is known), the default agent
     * first and the others in the server's order. With [showAll] off (an install from before 0.10 until its owner switches it on)
     * only the three old agents are shown, as they always were. Nothing known gives just the default agent.
     */
    fun contacts(server: List<ServerProfile>, assistantName: String, showAll: Boolean): List<Contact> {
        if (!showAll) return legacyContacts(assistantName)
        val defaultRow = server.firstOrNull { it.isDefault || it.name == "default" } ?: ServerProfile("default", isDefault = true)
        val rest = server.filter { it.name != defaultRow.name }
        return (listOf(defaultRow.copy(isDefault = true)) + rest).map { contact(it, assistantName) }
    }
}
