package app.kiro.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import app.kiro.AgentAttention
import app.kiro.Contacts
import app.kiro.data.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.pow

/** 0.9 top bar: one agent with a list, the live button, the hint for the others, touch targets and contrast. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TopBarTest {
    /** The agent list is process-wide (0.10: the server's list): these tests are about the three agents of 0.9.x. */
    @org.junit.Before fun contactsOf0912() = Contacts.install(Contacts.LEGACY)

    @get:Rule val rule = createComposeRule()

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun bar(
        selected: String = "default", busy: Set<String> = emptySet(), unseen: Set<String> = emptySet(),
        onSelect: (String) -> Unit = {}, onLive: () -> Unit = {},
    ) = rule.setContent {
        KiroTheme { ContactBar(selected, busy, onSelect, {}, {}, {}, {}, unseen = unseen, onLive = onLive) }
    }

    // ---- one agent ----

    @Test
    fun onlyTheChosenAgentIsShownAndTheOthersWaitInTheList() {
        bar(selected = "willie")
        rule.onNodeWithText("Willie").assertIsDisplayed()
        assertTrue("Kiro is not a tab any more", !shown("Kiro"))
        assertTrue("Batman is not a tab any more", !shown("Batman"))
    }

    @Test
    fun theListNamesEveryAgentMarksTheChosenOneAndPicksByTap() {
        val picked = mutableListOf<String>()
        bar(selected = "default", onSelect = { picked += it })
        rule.onNodeWithContentDescription("Kiro, Agent wechseln", substring = true).performClick()
        // Kiro is in the bar and in the list; Willie and Batman only in the list.
        assertEquals(2, rule.onAllNodesWithText("Kiro").fetchSemanticsNodes().size)
        rule.onNodeWithText("Willie").assertIsDisplayed()
        rule.onNodeWithText("Batman").assertIsDisplayed()
        rule.onNodeWithContentDescription("Kiro, Assistent, ausgewählt").assertIsDisplayed()
        rule.onNodeWithText("Willie").performClick()
        assertEquals(listOf("willie"), picked)
        assertTrue("the list closes after a pick", !shown("Batman"))
    }

    @Test
    fun busyAndNewAnswerShowUpInTheListWithText() {
        bar(selected = "default", busy = setOf("willie"), unseen = setOf("batman"))
        rule.onNodeWithContentDescription("Kiro, Agent wechseln", substring = true).performClick()
        rule.onNodeWithContentDescription("Willie, arbeitet gerade").assertIsDisplayed()
        rule.onNodeWithContentDescription("Batman, neue Antwort").assertIsDisplayed()
        rule.onNodeWithText("arbeitet gerade").assertIsDisplayed()
        rule.onNodeWithText("neue Antwort").assertIsDisplayed()
    }

    @Test
    fun theBarSaysInWordsThatAnotherAgentWorksOrHasANewAnswer() {
        bar(selected = "default", busy = setOf("willie"), unseen = setOf("batman"))
        rule.onNodeWithContentDescription("Kiro, Agent wechseln. Willie: arbeitet. Batman: neue Antwort").assertIsDisplayed()
    }

    @Test
    fun theAgentOnScreenWorkingItselfIsInTheDescriptionToo() {
        bar(selected = "batman", busy = setOf("batman"))
        rule.onNodeWithContentDescription("Batman, Agent wechseln. Batman arbeitet").assertIsDisplayed()
    }

    @Test
    fun withNothingGoingOnElsewhereTheDescriptionStaysShort() {
        bar(selected = "willie")
        rule.onNodeWithContentDescription("Willie, Agent wechseln").assertIsDisplayed()
    }

    @Test
    fun theChoiceSurvivesARestart() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Kiro is the start", "default", Settings(ctx).selectedContact)
        Settings(ctx).selectedContact = "batman"
        assertEquals("a new Settings object (= a new app start) reads it back", "batman", Settings(ctx).selectedContact)
    }

    // ---- live button ----

    @Test
    fun theLiveButtonIsNamedAndStartsTheLiveTalk() {
        var live = 0
        bar(onLive = { live++ })
        rule.onNodeWithContentDescription("Live-Gespräch starten").assertIsDisplayed().performClick()
        assertEquals(1, live)
    }

    @Test
    fun touchTargetsAreAtLeast48dp() {
        bar()
        rule.onNodeWithContentDescription("Live-Gespräch starten").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        rule.onNodeWithContentDescription("Kiro, Agent wechseln", substring = true).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        // The Material icon buttons are 40 dp to see and 48 dp to hit: the touch bounds are what counts.
        for (d in listOf("Neues Gespräch", "Heute erledigt", "Menü")) {
            val b = rule.onNodeWithContentDescription(d).fetchSemanticsNode().touchBoundsInRoot
            val dp = b.width / rule.density.density to b.height / rule.density.density
            assertTrue("$d touch target ${dp.first} x ${dp.second} dp", dp.first >= 47.5f && dp.second >= 47.5f)
        }
    }

    // ---- attention ----

    @Test
    fun anAgentWhoseTurnEndedWhileAnotherIsOnScreenKeepsAHintUntilOpened() {
        var unseen = emptySet<String>()
        // Willie runs, Kiro is open.
        unseen = AgentAttention.next(unseen, before = emptySet(), now = setOf("willie"), selected = "default")
        assertEquals(emptySet<String>(), unseen)
        // Willie finishes: a new answer waits.
        unseen = AgentAttention.next(unseen, before = setOf("willie"), now = emptySet(), selected = "default")
        assertEquals(setOf("willie"), unseen)
        // Nothing changes: the hint stays.
        unseen = AgentAttention.next(unseen, before = emptySet(), now = emptySet(), selected = "default")
        assertEquals(setOf("willie"), unseen)
        // Kiro finishing while Kiro is open is not news.
        assertEquals(setOf("willie"), AgentAttention.next(unseen, setOf("default"), emptySet(), "default"))
        // Willie is opened: hint gone.
        assertEquals(emptySet<String>(), AgentAttention.next(unseen, emptySet(), emptySet(), "willie"))
        assertEquals(listOf("willie"), AgentAttention.others("default", setOf("willie"), emptySet()).map { it.profile })
        assertEquals(Contacts.all.map { it.profile }.drop(1), AgentAttention.others("default", Contacts.all.map { it.profile }.toSet(), emptySet()).map { it.profile })
    }

    // ---- contrast over any content (same worst case as GlassTest: white behind the 80 % black bar) ----

    private fun lin(c: Float): Double = if (c <= 0.03928f) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    private fun lum(c: Color): Double = 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)
    private fun ratio(a: Color, b: Color): Double = maxOf(lum(a), lum(b)).let { hi -> minOf(lum(a), lum(b)).let { lo -> (hi + 0.05) / (lo + 0.05) } }
    private val worstBar = Glass.Tint.compositeOver(Color.White)

    @Test
    fun liveButtonAndSwitcherKeepTheirContrastOverAnyContent() {
        assertTrue("live icon on its disc", ratio(KiroColors.Ground, KiroColors.Cta) >= 4.5)
        assertTrue("live disc against the worst bar", ratio(KiroColors.Cta, worstBar) >= 3.0)
        assertTrue("agent name on the worst bar", ratio(KiroColors.Text, worstBar) >= 4.5)
        assertTrue("chevron on the worst bar", ratio(KiroColors.TextSoft, worstBar) >= 3.0)
        for (c in Contacts.all) {
            // the avatar letter sits on 20 % of the agent colour over the worst bar
            val disc = c.color.copy(alpha = 0.2f).compositeOver(worstBar)
            assertTrue("avatar letter of ${c.name} (graphic, 3:1)", ratio(c.color, disc) >= 3.0)
            assertTrue("hint dot of ${c.name} against the black ring", ratio(c.color, KiroColors.Ground) >= 3.0)
            // the list rows sit on Surface
            assertTrue("status text in the list", ratio(KiroColors.TextSoft, KiroColors.Surface) >= 4.5)
        }
    }

    // ---- Separate server control, primary actions, and the overflow alternative ----

    private fun barWithServer(server: String?, onServerTap: () -> Unit = {}, onNewChat: () -> Unit = {}, onInbox: () -> Unit = {}) =
        rule.setContent {
            KiroTheme {
                ContactBar(
                    "default", emptySet(), {}, onChats = {}, onNewChat = onNewChat, onReload = {}, onSettings = {},
                    onInbox = onInbox, serverLabel = server, onServerTap = onServerTap,
                )
            }
        }

    @Test
    fun theServerStandsAboveTheAgent() {
        barWithServer("Mein PC")
        val server = rule.onNodeWithText("Server: Mein PC").assertIsDisplayed().assertHasClickAction()
        val agent = rule.onNodeWithContentDescription("Kiro, Agent wechseln").assertIsDisplayed().assertHasClickAction()
        assertTrue(server.fetchSemanticsNode().boundsInRoot.bottom <= agent.fetchSemanticsNode().boundsInRoot.top)
    }

    @Test
    fun theServerControlHasARealTargetAndOpensTheServerList() {
        var taps = 0
        barWithServer("Mein PC", onServerTap = { taps++ })
        rule.onNodeWithText("Server: Mein PC").assertWidthIsAtLeast(160.dp).assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, taps)
    }

    @Test
    fun longServerNameAndUpdateLeaveThePrimaryActionsUsableAtLargeFontSize() {
        val server = "A very long server name to check at large font size"
        var updates = 0
        var history = 0
        rule.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f)) {
                KiroTheme {
                    Box(Modifier.width(320.dp)) {
                        ContactBar(
                            "default", emptySet(), {}, onChats = { history++ }, onNewChat = {}, onReload = {}, onSettings = {},
                            serverLabel = server, onServerTap = {}, hermesUpdate = true, onHermesUpdate = { updates++ },
                        )
                    }
                }
            }
        }
        rule.onNodeWithText("Server: $server").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        for (action in listOf("Kiro, Agent wechseln", "Live-Gespräch starten", "Neues Gespräch", "Heute erledigt", "Menü")) {
            rule.onNodeWithContentDescription(action).assertIsDisplayed().assertHasClickAction()
        }
        rule.onNodeWithText("Hermes-Update verfügbar").assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, updates)
        rule.onNodeWithContentDescription("Gespräche").assertDoesNotExist()
        rule.onNodeWithContentDescription("Menü").performClick()
        rule.onNodeWithText("Gespräche").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(1, history)
    }

    @Test
    fun theNewConversationButtonIsInTheBarAndNamesItself() {
        var newChats = 0
        barWithServer(null, onNewChat = { newChats++ })
        rule.onNodeWithContentDescription("Neues Gespräch").assertIsDisplayed().performClick()
        assertEquals(1, newChats)
    }

    @Test
    fun theBellStaysNextToIt() {
        var inbox = 0
        barWithServer(null, onInbox = { inbox++ })
        rule.onNodeWithContentDescription("Heute erledigt").assertIsDisplayed().performClick()
        assertEquals(1, inbox)
    }
}
