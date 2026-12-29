package app.kiro.ui

import android.content.Context
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.test.core.app.ApplicationProvider
import app.kiro.Contacts
import app.kiro.Draft
import app.kiro.media.MediaCache
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.ChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private val noActions = ChatActions({}, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}, {}, {})

/**
 * 0.8.1: after the user's own send the chat is at the very bottom (also from far up), the "to the newest message" button shows only
 * when the list is not at the bottom and brings it back, the search jump is left alone, and older pages do not pull the list down.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h800dp-xxhdpi")
class ChatScrollTest {
    @get:Rule val compose = createComposeRule()

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val button = "Zur neuesten Nachricht"

    private fun pairs(from: Int, to: Int): List<ChatItem> =
        (from..to).flatMap { listOf(ChatItem.User("u$it", "Frage $it"), ChatItem.Assistant("a$it", "Antwort $it mit etwas mehr Text, damit die Zeile eine Höhe hat.", streaming = false)) }

    private var items by mutableStateOf<List<ChatItem>>(emptyList())
    private var find by mutableStateOf<String?>(null)
    private var findDone = 0

    private fun show(initial: List<ChatItem>, findText: String? = null, historyCursor: String? = null, openHistory: (() -> Unit)? = null) {
        items = initial
        find = findText
        compose.setContent {
            KiroTheme {
                ChatScreen(
                    Contacts.all.first(), ChatScreenState(chat = ChatState(items = items), sessionId = "local-1", historyCursor = historyCursor),
                    Draft(), MediaCache(ctx) { null }, noActions,
                    findText = find, findSession = "local-1", onFindDone = { find = null; findDone++ },
                    onOpenHistory = openHistory,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun scrollRange(): ScrollAxisRange =
        compose.onNode(hasScrollAction()).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]

    private fun atBottom() = scrollRange().let { it.value() >= it.maxValue() }

    private fun buttonShown() = compose.onAllNodesWithContentDescriptionCompat(button)

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithContentDescriptionCompat(d: String) =
        onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(d))).fetchSemanticsNodes().isNotEmpty()

    /** A real drag (several frames), as a finger: the list notices the user left the bottom. */
    private fun dragUp() {
        repeat(8) { compose.onNode(hasScrollAction()).performTouchInput { swipeDown() } }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(400) // the button waits a moment before it appears
        compose.waitForIdle()
    }

    @Test
    fun opensAtTheBottomWithoutTheButton() {
        show(pairs(1, 40))
        assertTrue("the chat opens at the newest message", atBottom())
        assertFalse(buttonShown())
        compose.onNodeWithText("Antwort 40", substring = true).assertIsDisplayed()
    }

    @Test
    fun aVerticalDragInTheHistoryStartZoneStillScrollsTheChat() {
        var opens = 0
        show(pairs(1, 40), openHistory = { opens++ })
        val x = 42 * compose.density.density
        compose.onNode(hasScrollAction()).performTouchInput {
            swipe(Offset(x, height * 0.3f), Offset(x, height * 0.7f), durationMillis = 450)
        }
        assertFalse(atBottom())
        assertEquals(0, opens)
        compose.onNode(hasScrollAction()).performTouchInput {
            swipe(Offset(x, centerY), center, durationMillis = 250)
        }
        assertEquals(1, opens)
    }

    @Test
    fun aMessageLevelHorizontalDragHasPriorityOverHistory() {
        var opens = 0
        var childDistance = 0f
        compose.setContent {
            Box(Modifier.fillMaxSize().chatHistorySwipe { opens++ }) {
                Box(Modifier.fillMaxSize().pointerInput(Unit) {
                    detectHorizontalDragGestures { change, distance ->
                        change.consume()
                        childDistance += distance
                    }
                })
            }
        }
        val x = 42 * compose.density.density
        compose.onRoot().performTouchInput { swipe(Offset(x, centerY), center, durationMillis = 250) }
        assertTrue("the child drag received movement", childDistance > 0)
        assertEquals(0, opens)
    }

    @Test
    fun theButtonAppearsOnlyWhenNotAtTheBottomAndBringsYouBack() {
        show(pairs(1, 40))
        dragUp()
        assertFalse("scrolled up", atBottom())
        assertTrue("button while away from the bottom", buttonShown())
        compose.onNodeWithContentDescription(button).performClick()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertTrue("tapping scrolls all the way down", atBottom())
        assertFalse("and the button is gone", buttonShown())
    }

    @Test
    fun followingTheAnswerResumesAfterTheButton() {
        show(pairs(1, 40))
        dragUp()
        compose.onNodeWithContentDescription(button).performClick()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        // the answer keeps growing: still at the bottom without the user doing anything
        items = items.dropLast(1) + ChatItem.Assistant("a40", "Antwort 40 " + "und weiter ".repeat(200), streaming = true)
        compose.waitForIdle()
        assertTrue("follows the growing last message down to its end", atBottom())
        assertFalse(buttonShown())
    }

    @Test
    fun scrolledUpTheListStaysAndAnAnswerOnlyAddsTheDot() {
        show(pairs(1, 40))
        dragUp()
        val before = scrollRange().value()
        items = items + ChatItem.Assistant("a41", "Neue Antwort unten", streaming = false)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        assertFalse("not pulled down while reading", atBottom())
        assertEquals("position kept", before, scrollRange().value(), 1f)
        assertTrue(buttonShown())
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Neue Nachrichten")).assertIsDisplayed()
    }

    @Test
    fun afterSendingFromFarUpTheChatIsAtTheBottom() {
        show(pairs(1, 40))
        dragUp()
        assertFalse(atBottom())
        items = items + ChatItem.User("u41", "Meine neue Frage")
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertTrue("own message: all the way down", atBottom())
        assertFalse(buttonShown())
        compose.onNodeWithText("Meine neue Frage", substring = true).assertIsDisplayed()
        // and the answer is followed afterwards
        items = items + ChatItem.Assistant("a41", "Antwort " + "lang ".repeat(300), streaming = true)
        compose.waitForIdle()
        assertTrue(atBottom())
    }

    @Test
    fun olderPagesDoNotPullTheListDown() {
        show(pairs(21, 50), historyCursor = "c1")
        dragUp()
        assertFalse(atBottom())
        items = pairs(1, 20) + items // an older page is prepended: more user messages, but the last one is the same
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertFalse("still where the reader was", atBottom())
        assertTrue(buttonShown())
    }

    @Test
    fun theSearchJumpIsNotDisturbed() {
        show(pairs(1, 40), findText = "Frage 7")
        compose.waitForIdle()
        assertEquals("the search was answered once", 1, findDone)
        compose.onNodeWithText("Frage 7", substring = true).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        assertFalse("the hit is not left for the bottom", atBottom())
        // a late token does not drag the list away from the hit
        items = items.dropLast(1) + ChatItem.Assistant("a40", "Antwort 40 ergänzt", streaming = true)
        compose.waitForIdle()
        compose.onNodeWithText("Frage 7", substring = true).assertIsDisplayed()
        assertTrue("the button offers the way back", buttonShown())
    }

    // ---- pure helpers ----

    @Test
    fun sentTrackerTellsOwnSendsFromOtherChanges() {
        val t = SentTracker()
        assertTrue("opening a chat", t.consume(2, "u2", 0))
        assertFalse("nothing changed", t.consume(2, "u2", 0))
        assertTrue("one more user message at the end", t.consume(3, "u3", 0))
        assertFalse("an older page: more users but the same last one", t.consume(8, "u3", 0))
        assertFalse("a reload with other ids but the same count", t.consume(8, "x8", 0))
        assertTrue("a message goes into the offline queue", t.consume(8, "x8", 1))
        assertFalse("it leaves the outbox and appears as a message: the same send", t.consume(9, "u9", 0))
    }

    @Test
    fun theJumpIsSmoothOnlyOverAShortDistance() {
        assertTrue(smoothToEnd(lastVisibleIndex = 9, endIndex = 10))
        assertTrue(smoothToEnd(lastVisibleIndex = 6, endIndex = 10))
        assertFalse("far away: direct", smoothToEnd(lastVisibleIndex = 5, endIndex = 10))
        assertFalse("already there", smoothToEnd(lastVisibleIndex = 10, endIndex = 10))
        assertFalse("nothing laid out", smoothToEnd(lastVisibleIndex = -1, endIndex = 10))
    }
}
