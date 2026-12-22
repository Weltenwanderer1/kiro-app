package app.kiro.outbox

import app.kiro.protocol.verbatim
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.test.core.app.ApplicationProvider
import app.kiro.Contacts
import app.kiro.Draft
import app.kiro.media.MediaCache
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.QueueStatus
import app.kiro.protocol.QueuedAttachment
import app.kiro.protocol.QueuedMessage
import app.kiro.ui.ChatActions
import app.kiro.ui.ChatScreen
import app.kiro.ui.KiroTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The bubbles of the offline queue and the widget's "Schreiben" focus, as the chat shows them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class OutboxUiTest {
    @get:Rule val compose = createComposeRule()

    private val log = mutableListOf<String>()
    private val actions = ChatActions(
        onSend = {}, onStop = {}, onSteer = {}, onDraftText = {}, onPickImage = {}, onPickFile = {}, onCamera = {}, onRemoveAttachment = {},
        onAnswer = { _, _ -> }, onRetry = {}, onReload = {}, onLoadOlder = {}, onDismissError = {},
        onQueuedSendNow = { log += "now:$it" }, onQueuedEdit = { log += "edit:$it" }, onQueuedDiscard = { log += "discard:$it" },
    )

    private fun q(id: String, text: String, status: QueueStatus = QueueStatus.WAITING, error: String? = null, files: List<QueuedAttachment> = emptyList()) =
        QueuedMessage(id, "default", "s1", text, files, 1L, status, error?.let { verbatim(it) })

    private fun show(queued: List<QueuedMessage>, focusRequest: Int = 0) = compose.setContent {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        KiroTheme { ChatScreen(Contacts.all.first(), ChatScreenState(), Draft(), MediaCache(ctx) { null }, actions, queued = queued, focusRequest = focusRequest) }
    }

    @Test fun aWaitingMessageShowsItsTextAndTheWaitingLine() {
        show(listOf(q("a", "Bin gleich da", files = listOf(QueuedAttachment("plan.pdf", false, "application/pdf", "a/0.enc", "k")))))
        compose.onNodeWithText("Bin gleich da").assertIsDisplayed()
        compose.onNodeWithText("⏳ wartet auf Verbindung").assertIsDisplayed()
        assertEquals(1, compose.onAllNodesWithText("plan.pdf", substring = true).fetchSemanticsNodes().size)
        assertTrue("the empty-chat hint is gone while a message waits", compose.onAllNodesWithText("Schreib etwas", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun aRefusedMessageSaysWhy() {
        show(listOf(q("a", "x", error = "Anhang nicht mehr lesbar")))
        compose.onNodeWithText("Anhang nicht mehr lesbar").assertIsDisplayed()
    }

    @Test fun theDotsOfAWaitingMessageOfferCopySendNowEditAndDiscard() {
        show(listOf(q("a", "Lang drücken")))
        compose.onNodeWithContentDescription("Nachrichten-Optionen").performClick()
        compose.onNodeWithText("Ganze Nachricht kopieren").assertIsDisplayed()
        compose.onNodeWithText("Jetzt senden").assertIsDisplayed()
        compose.onNodeWithText("Bearbeiten").assertIsDisplayed()
        compose.onNodeWithText("Verwerfen").assertIsDisplayed()
        compose.onNodeWithText("Bearbeiten").performClick()
        assertEquals(listOf("edit:a"), log)
    }

    @Test fun sendNowAndDiscardFromTheMenu() {
        show(listOf(q("a", "Eins"), q("b", "Zwei")))
        compose.onAllNodesWithContentDescription("Nachrichten-Optionen")[0].performClick()
        compose.onNodeWithText("Jetzt senden").performClick()
        compose.onAllNodesWithContentDescription("Nachrichten-Optionen")[1].performClick()
        compose.onNodeWithText("Verwerfen").performClick()
        assertEquals(listOf("now:a", "discard:b"), log)
    }

    /** 0.14.3: both were silent for a screen reader. */
    @Test fun theStopButtonAndTheRemoveCrossHaveNames() {
        compose.setContent {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            KiroTheme {
                androidx.compose.foundation.layout.Column {
                    app.kiro.ui.AttachmentChip("plan.pdf") { log += "remove" }
                    ChatScreen(Contacts.all.first(), ChatScreenState(chat = app.kiro.protocol.ChatState(running = true)), Draft(), MediaCache(ctx) { null }, actions)
                }
            }
        }
        compose.onNodeWithContentDescription("Antwort stoppen").assertIsDisplayed()
        compose.onNodeWithContentDescription("plan.pdf entfernen").performClick()
        assertEquals(listOf("remove"), log)
    }

    @Test fun aTooOldMessageAsksWithTwoButtons() {
        show(listOf(q("a", "Von gestern", status = QueueStatus.ASK)))
        compose.onNodeWithText("Von gestern").assertIsDisplayed()
        compose.onNodeWithText("Noch senden?", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Senden").performClick()
        compose.onAllNodesWithText("Verwerfen")[0].performClick()
        assertEquals(listOf("now:a", "discard:a"), log)
    }

    @Test fun theWidgetsWriteRequestPutsTheCursorInTheComposer() {
        var tick by mutableIntStateOf(0)
        compose.setContent {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            KiroTheme { ChatScreen(Contacts.all.first(), ChatScreenState(), Draft(), MediaCache(ctx) { null }, actions, focusRequest = tick) }
        }
        compose.waitForIdle()
        assertTrue("no focus without a request", compose.onAllNodes(isFocused()).fetchSemanticsNodes().isEmpty())
        tick = 1
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodes(isFocused()).fetchSemanticsNodes().size)
    }
}
