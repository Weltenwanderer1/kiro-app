package app.kiro.push

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.kiro.ui.InboxFilter
import app.kiro.ui.InboxScreen
import app.kiro.ui.KiroTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 0.5: reports (tag `bericht`) get a symbol and the "Berichte" chip; nothing else about the inbox changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InboxReportTest {
    @get:Rule val compose = createComposeRule()

    private val now = System.currentTimeMillis() / 1000
    private val report = InboxItem("r", now - 10, "Morgenbrief", "Bericht von heute", 3, tags = listOf("bericht"))
    private val plain = InboxItem("p", now - 20, "Kiro ist fertig", "Fertig", 3)
    private val action = InboxItem("a", now - 30, "Timer", "5 Minuten", 3, status = "done")

    @Test fun theParserReadsTheTagsOfAMessage() {
        val m = (NtfyParser.parse("""{"id":"1","time":5,"event":"message","topic":"kiro","title":"Job","message":"x","priority":3,"tags":["Bericht","  ","cron"]}""") as NtfyLine.Message).message
        assertEquals(listOf("bericht", "cron"), m.tags)
        val none = (NtfyParser.parse("""{"id":"2","time":5,"event":"message","topic":"kiro","message":"x"}""") as NtfyLine.Message).message
        assertEquals(emptyList<String>(), none.tags)
        val odd = (NtfyParser.parse("""{"id":"3","time":5,"event":"message","topic":"kiro","message":"x","tags":"bericht"}""") as NtfyLine.Message).message
        assertEquals("tags that are not a list are ignored, not a crash", emptyList<String>(), odd.tags)
    }

    @Test fun theTagSurvivesTheInboxAndTheFile() {
        val inbox = Inbox(InboxStorage { }, writer = { it.run() })
        inbox.load(emptyList())
        inbox.add(NtfyMessage("1", System.currentTimeMillis() / 1000, "Job", "Text", 3, tags = listOf("bericht")))
        assertTrue(inbox.find("1")!!.isReport)
        val again = FileInboxStorage.decode(FileInboxStorage.encode(inbox.items.value))
        assertEquals(listOf("bericht"), again.single().tags)
        assertTrue(again.single().isReport)
        // an old file without the field
        assertFalse(FileInboxStorage.decode("""{"v":1,"items":[{"id":"x","time":1,"title":"t","message":"m","priority":3,"read":false}]}""").single().isReport)
    }

    @Test fun theProcessorHandsTheTagToTheNotificationToo() {
        val seen = mutableListOf<InboxItem>()
        val notifier = object : PushNotifier {
            override fun message(item: InboxItem) { seen += item }
            override fun turnDone(profile: String, firstLine: String?) = Unit
            override fun needsYou(profile: String) = Unit
        }
        val inbox = Inbox(InboxStorage { }, writer = { it.run() }).also { it.load(emptyList()) }
        val state = MemoryPushState()
        PushProcessor(state, inbox, notifier).handle(NtfyMessage("9", System.currentTimeMillis() / 1000, "Job", "Text", 3, tags = listOf("bericht")))
        assertTrue(seen.single().isReport)
    }

    @Test fun theFilterKeepsOnlyReportsOrEverything() {
        val all = listOf(report, plain, action)
        assertEquals(all, InboxFilter.apply(all, reportsOnly = false))
        assertEquals(listOf(report), InboxFilter.apply(all, reportsOnly = true))
        assertEquals(emptyList<InboxItem>(), InboxFilter.apply(listOf(plain), reportsOnly = true))
    }

    private fun show(list: List<InboxItem>, focus: String? = null) = compose.setContent {
        KiroTheme { InboxScreen(list, list.count { !it.read }, focus, { }, { }, { }, { }) }
    }

    @Test fun theChipFiltersAndOnlyReportsCarryTheSymbol() {
        show(listOf(report, plain))
        compose.onNodeWithText("Morgenbrief").assertIsDisplayed()
        compose.onNodeWithText("Kiro ist fertig").assertIsDisplayed()
        assertEquals("only the report has the symbol", 1, compose.onAllNodesWithContentDescription("Bericht").fetchSemanticsNodes().size)
        compose.onNodeWithText("Berichte").performClick()
        compose.onNodeWithText("Morgenbrief").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Kiro ist fertig").fetchSemanticsNodes().size)
        compose.onNodeWithText("Alle").performClick()
        compose.onNodeWithText("Kiro ist fertig").assertIsDisplayed()
    }

    @Test fun noReportsSaysSoInsteadOfShowingNothing() {
        show(listOf(plain))
        compose.onNodeWithText("Berichte").performClick()
        compose.onNodeWithText("Noch keine Berichte.").assertIsDisplayed()
    }

    @Test fun aTappedNotificationOfANonReportLeavesTheFilterAlone() {
        show(listOf(report, plain), focus = "p")
        compose.waitForIdle()
        compose.onNodeWithText("Kiro ist fertig").assertIsDisplayed()
    }
}
