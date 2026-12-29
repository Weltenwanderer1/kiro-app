package app.kiro.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import app.kiro.Contacts
import app.kiro.Draft
import app.kiro.media.MediaCache
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.ChatState
import app.kiro.protocol.QueuedMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.12: the text of the user's own bubbles and of Kiro's answers is selectable and copyable with the normal Android handles; a link
 * still opens on a tap; the menu of a waiting message no longer sits on the long press; nothing is copied unless the user asks.
 * The system's floating toolbar is a separate window: "Kopieren" is exercised through the selection container's own shortcut (Ctrl+C).
 */
@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class BubbleCopyTest {
    @get:Rule val compose = createComposeRule()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private var sdk = 0

    /** The selection magnifier (API 28+) needs a real surface, which Robolectric does not have: the tests run as on API 27, where there is none. */
    @org.junit.Before fun withoutMagnifier() {
        sdk = android.os.Build.VERSION.SDK_INT
        org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", 27)
    }
    @org.junit.After fun restoreSdk() = org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", sdk)

    private val opened = mutableListOf<String>()
    private val uriHandler = object : UriHandler { override fun openUri(uri: String) { opened += uri } }

    private fun clip(): String? = (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.text?.toString()
    private fun clearClip() = (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).clearPrimaryClip()

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        clearClip()
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides uriHandler) { KiroTheme { Column { content() } } }
        }
    }

    private fun longPress(text: String) {
        compose.onNodeWithText(text).performTouchInput { longClick() }
        compose.waitForIdle()
    }

    /** The two drag handles of a selection are popups with their own semantics node; no handles, no selection. */
    private fun selectionShown() = compose.onAllNodes(SemanticsMatcher("selection handle") { n -> n.config.any { it.key.name == "SelectionHandleInfo" } }, useUnmergedTree = true)
        .fetchSemanticsNodes().isNotEmpty()

    /** What "Kopieren" does, by the shortcut the selection container itself understands (the floating toolbar is a system window). */
    private fun copyShortcut() {
        compose.onAllNodes(androidx.compose.ui.test.isRoot())[0].performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.C); keyUp(Key.CtrlLeft) }
        compose.waitForIdle()
    }


    @Test fun aPartOfKirosAnswerCanBeSelectedAndCopiedNotOnlyEverything() {
        show { AssistantBubble(ChatItem.Assistant("a", "Hallo Anna, das Wetter ist sonnig.", streaming = false), MediaCache(ctx) { null }) }
        longPress("Hallo Anna, das Wetter ist sonnig.")
        assertTrue("the selection toolbar is offered", selectionShown())
        assertNull("nothing is copied by the selection itself", clip())
        copyShortcut()
        val copied = clip()
        assertNotNull(copied)
        assertTrue("a part, not the whole answer: $copied", copied!!.isNotEmpty() && copied.length < "Hallo Anna, das Wetter ist sonnig.".length)
        assertTrue("Hallo Anna, das Wetter ist sonnig.".contains(copied.trim()))
    }

    @Test fun aLongPressAndDragOnAnAnswerNearTheLeftCannotOpenHistory() {
        var history = 0
        val answer = "There are several words here to drag a selection across."
        show {
            ChatScreen(
                Contacts.all.first(), ChatScreenState(chat = ChatState(items = listOf(ChatItem.Assistant("a", answer, streaming = false)))),
                Draft(), MediaCache(ctx) { null }, ChatActions({}, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}, {}, {}),
                onOpenHistory = { history++ },
            )
        }
        val offset = compose.density.density
        compose.onNodeWithText(answer).performTouchInput {
            val at = Offset(26 * offset, centerY) // 42 dp from the left of the chat body, over the answer's text
            down(at)
            advanceEventTime(750)
            moveTo(at + Offset(122 * offset, 0f))
            up()
        }
        assertEquals(0, history)
        assertTrue("text selection is still offered", selectionShown())
        copyShortcut()
        assertTrue("a part of the answer was selected", clip()?.let { it.isNotBlank() && it.length < answer.length } == true)
    }

    @Test fun theUsersOwnBubbleIsSelectableToo() {
        show { UserBubble(ChatItem.User("u", "Bitte merk dir diesen Satz"), onRetry = {}) }
        longPress("Bitte merk dir diesen Satz")
        assertTrue("selection handles are shown", selectionShown())
        copyShortcut()
        val copied = clip()!!
        assertTrue(copied.isNotBlank() && "Bitte merk dir diesen Satz".contains(copied.trim()))
    }

    @Test fun aLinkInAnAnswerStillOpensOnATap() {
        show { AssistantBubble(ChatItem.Assistant("a", "Siehe [die Doku](https://example.org/doku) dazu.", streaming = false), MediaCache(ctx) { null }) }
        val node = compose.onNodeWithText("Siehe die Doku dazu.")
        val layouts = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val box = layouts.single().getBoundingBox("Siehe die ".length + 2)
        node.performTouchInput { click(box.center) }
        compose.waitForIdle()
        assertEquals(listOf("https://example.org/doku"), opened)
        assertFalse("a tap is no selection", selectionShown())
    }

    private fun showLink() {
        show { AssistantBubble(ChatItem.Assistant("a", "Siehe [die Doku](https://example.org/doku) dazu.", streaming = false), MediaCache(ctx) { null }) }
    }

    /** The centre of the link text "die Doku" of the sample answer, found through the text layout. */
    private fun linkCenter(): androidx.compose.ui.geometry.Offset {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Siehe die Doku dazu.").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        return layouts.single().getBoundingBox("Siehe die ".length + 2).center
    }

    @Test fun aLongPressOnALinkSelectsAndOpensNothing() {
        showLink()
        val at = linkCenter()
        compose.onNodeWithText("Siehe die Doku dazu.").performTouchInput { longClick(at) }
        compose.waitForIdle()
        assertEquals("a long press never opens the link", emptyList<String>(), opened)
        assertTrue("a long press on a link starts the selection", selectionShown())
    }

    @Test fun aTapAfterALongPressOnTheLinkStillOpensItExactlyOnce() {
        showLink()
        val at = linkCenter()
        compose.onNodeWithText("Siehe die Doku dazu.").performTouchInput { longClick(at) }
        compose.waitForIdle()
        assertTrue(opened.isEmpty())
        compose.onNodeWithText("Siehe die Doku dazu.").performTouchInput { click(at) }
        compose.waitForIdle()
        assertEquals(listOf("https://example.org/doku"), opened)
    }

    @Test fun theRightHalfOfTheLastLetterOfALinkOpensItToo() {
        showLink()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Siehe die Doku dazu.").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val last = layouts.single().getBoundingBox("Siehe die Doku".length - 1) // the "u" of "Doku"
        compose.onNodeWithText("Siehe die Doku dazu.").performTouchInput { click(androidx.compose.ui.geometry.Offset(last.right - 1f, last.center.y)) }
        compose.waitForIdle()
        assertEquals(listOf("https://example.org/doku"), opened)
    }

    @Test fun aSwipeStartingOnALinkOpensNothing() {
        showLink()
        val at = linkCenter()
        compose.onNodeWithText("Siehe die Doku dazu.").performTouchInput { swipe(at, at + androidx.compose.ui.geometry.Offset(150f, 0f), 120) }
        compose.waitForIdle()
        assertEquals(emptyList<String>(), opened)
    }

    @Test fun aTapOnPlainTextNextToTheLinkOpensNothing() {
        showLink()
        compose.onNodeWithText("Siehe die Doku dazu.").performTouchInput { click(androidx.compose.ui.geometry.Offset(4f, centerY)) }
        compose.waitForIdle()
        assertEquals(emptyList<String>(), opened)
    }

    @Test fun codeBlocksAndMarkdownStillRenderInsideTheSelection() {
        show { AssistantBubble(ChatItem.Assistant("a", "Das ist **fett** und `inline`.\n\n```kotlin\nval x = 1\n```\n\n- Punkt eins", streaming = false), MediaCache(ctx) { null }) }
        assertTrue(compose.onAllNodesWithText("Das ist fett und inline.").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("val x = 1").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("Punkt eins").fetchSemanticsNodes().isNotEmpty())
        longPress("val x = 1")
        assertTrue("code can be selected as well", selectionShown())
    }

    // ---- the waiting message: selection on the long press, the menu on the ⋮ ----

    private fun waiting(text: String) = QueuedMessage("q1", "default", "s1", text, emptyList(), 1L)

    @Test fun aLongPressOnAWaitingMessageSelectsItsTextAndDoesNotOpenTheMenu() {
        show { QueuedBubble(waiting("Wartende Nachricht"), {}, {}, {}) }
        longPress("Wartende Nachricht")
        assertTrue("selection handles are shown", selectionShown())
        assertTrue(compose.onAllNodesWithText("Jetzt senden").fetchSemanticsNodes().isEmpty())
        assertNull(clip())
    }

    @Test fun theMenuOfAWaitingMessageIsOnTheDotsAndOffersCopyingTheWholeMessage() {
        val log = mutableListOf<String>()
        show { QueuedBubble(waiting("Wartende Nachricht"), { log += "now" }, { log += "edit" }, { log += "discard" }) }
        compose.onAllNodesWithContentDescription("Nachrichten-Optionen")[0].performClick()
        assertTrue(compose.onAllNodesWithText("Jetzt senden").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("Bearbeiten").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("Verwerfen").fetchSemanticsNodes().isNotEmpty())
        assertNull("opening the menu copies nothing", clip())
        compose.onNodeWithText("Ganze Nachricht kopieren").performClick()
        assertEquals("Wartende Nachricht", clip())
        assertTrue("copying is no send, edit or discard", log.isEmpty())
    }

    @Test fun theDotsOfAWaitingAndAPlannedMessageHaveATouchTargetOf48dp() {
        show {
            QueuedBubble(waiting("Wartende Nachricht"), {}, {}, {})
            ScheduledBubble(app.kiro.protocol.ScheduledMessage("s", "default", "s1", "Geplante Nachricht", emptyList(), System.currentTimeMillis() + 3_600_000, 1L), System.currentTimeMillis(), {}, {}, {}, {})
        }
        val dots = compose.onAllNodesWithContentDescription("Nachrichten-Optionen")
        assertEquals(2, dots.fetchSemanticsNodes().size)
        for (i in 0 until 2) dots[i].assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }

    @Test fun aLongPressOnAPlannedMessageSelectsItsTextAndOnlyTheDotsOrATapOpenTheMenu() {
        val m = app.kiro.protocol.ScheduledMessage("s", "default", "s1", "Geplante Nachricht", emptyList(), System.currentTimeMillis() + 3_600_000, 1L)
        show { ScheduledBubble(m, System.currentTimeMillis(), {}, {}, {}, {}) }
        longPress("Geplante Nachricht")
        assertTrue("selection handles are shown", selectionShown())
        assertTrue(compose.onAllNodesWithText("Zeit ändern").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Geplante Nachricht").performClick() // a plain tap still opens it
        assertTrue(compose.onAllNodesWithText("Ganze Nachricht kopieren").fetchSemanticsNodes().isNotEmpty())
    }
}
