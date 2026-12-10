package app.kiro.done

import app.kiro.Contacts
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.kiro.ui.DoneScreen
import app.kiro.ui.KiroTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DoneScreenTest {
    /** The agent list is process-wide (0.10: the server's list): these tests are about the three agents of 0.9.x. */
    @org.junit.Before fun contactsOf0912() = Contacts.install(Contacts.LEGACY)

    @get:Rule val compose = createComposeRule()

    private val now = System.currentTimeMillis()
    private val fresh = DoneEntry("default", "s1", "Steuer vorbereiten", "Die Unterlagen sind sortiert.", now - 60_000, isNew = true)
    private val seen = DoneEntry("willie", "s2", "Anzeige prüfen", "Alles in Ordnung.", now - 3_600_000, isNew = false)

    private val opened = mutableListOf<DoneEntry>()
    private var reports = 0
    private var back = 0

    private fun show(list: DoneList, reportCount: Int = 15, unread: Int = 3) = compose.setContent {
        KiroTheme { DoneScreen(list, reportCount, unread, { opened += it }, { reports++ }, { back++ }) }
    }

    @Test fun showsTheDoneCardsWithTheNewOneMarkedAndTheQuietReportsRowAtTheBottom() {
        show(DoneList(listOf(fresh, seen)))
        compose.onNodeWithText("Heute erledigt").assertIsDisplayed()
        compose.onNodeWithText("1 neu").assertIsDisplayed()
        compose.onNodeWithText("Steuer vorbereiten").assertIsDisplayed()
        compose.onNodeWithText("Die Unterlagen sind sortiert.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Neu erledigt").assertIsDisplayed()
        compose.onNodeWithContentDescription("Erledigt").assertIsDisplayed()
        compose.onNodeWithText("Willie").assertIsDisplayed() // another agent is named, Kiro is not
        compose.onNodeWithText("Berichte (15)").assertIsDisplayed()
    }

    @Test fun aTapOpensTheConversationAndTheReportsRowOpensTheReports() {
        show(DoneList(listOf(fresh, seen)))
        compose.onNodeWithText("Anzeige prüfen").performClick()
        assertEquals(listOf(seen), opened)
        compose.onNodeWithText("Berichte (15)").performClick()
        assertEquals(1, reports)
        compose.onNodeWithContentDescription("Zurück").performClick()
        assertEquals(1, back)
    }

    @Test fun emptyTodayShowsTheHintAndTheReportsStayReachable() {
        show(DoneList(), reportCount = 2, unread = 0)
        compose.onNodeWithText("Heute ist noch nichts fertig geworden.").assertIsDisplayed()
        compose.onNodeWithText("Berichte (2)").assertIsDisplayed().performClick()
        assertEquals(1, reports)
    }
}
