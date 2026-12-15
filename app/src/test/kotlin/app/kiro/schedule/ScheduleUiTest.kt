package app.kiro.schedule

import app.kiro.i18n.text
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import app.kiro.Contacts
import app.kiro.Draft
import app.kiro.media.MediaCache
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.ScheduleText
import app.kiro.protocol.ScheduledMessage
import app.kiro.protocol.ScheduledOutcome
import app.kiro.ui.ChatActions
import app.kiro.ui.ChatScreen
import app.kiro.ui.ExactAlarmDialog
import app.kiro.ui.KiroTheme
import app.kiro.ui.ScheduleSheet
import app.kiro.ui.ScheduledScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId

/** "Senden planen" as the user touches it: tap sends, hold plans; the sheet refuses the past; planned messages show and offer their four actions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class ScheduleUiTest {
    @get:Rule val compose = createComposeRule()

    private val log = mutableListOf<String>()
    private val zone = ZoneId.systemDefault()
    private fun at(h: Int, mi: Int, day: Int = 8) = LocalDateTime.of(2026, 12, day, h, mi).atZone(zone).toInstant().toEpochMilli()
    private val noon = at(12, 0)

    private val actions = ChatActions(
        onSend = { log += "send" }, onStop = {}, onSteer = {}, onDraftText = {}, onPickImage = {}, onPickFile = {}, onCamera = {}, onRemoveAttachment = {},
        onAnswer = { _, _ -> }, onRetry = {}, onReload = {}, onLoadOlder = {}, onDismissError = {},
        onSchedule = { log += "schedule" },
        onScheduledChangeTime = { log += "time:$it" }, onScheduledSendNow = { log += "now:$it" },
        onScheduledEdit = { log += "edit:$it" }, onScheduledDelete = { log += "delete:$it" },
    )

    private fun msg(id: String, text: String, due: Long) = ScheduledMessage(id, "default", "s1", text, emptyList(), due, 0L)

    private fun chat(draft: Draft = Draft(), scheduled: List<ScheduledMessage> = emptyList()) = compose.setContent {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        KiroTheme { ChatScreen(Contacts.all.first(), ChatScreenState(), draft, MediaCache(ctx) { null }, actions, scheduled = scheduled) }
    }

    // ---- the send button ----

    @Test fun aTapSendsAndAHoldPlans() {
        chat(Draft(text = "Hallo"))
        compose.onNodeWithContentDescription("Senden").performClick()
        assertEquals(listOf("send"), log)
        compose.onNodeWithContentDescription("Senden").performTouchInput { longClick() }
        assertEquals("the hold plans and does not also send", listOf("send", "schedule"), log)
    }

    @Test fun anEmptyComposerHasNoSendButtonToHold() {
        // The microphone takes its place (as before 0.9.4): there is nothing to plan.
        chat(Draft(text = ""))
        assertTrue(compose.onAllNodesWithContentDescription("Senden").fetchSemanticsNodes().isEmpty())
        assertTrue(log.isEmpty())
    }

    @Test fun whileATurnRunsTheButtonSaysItQueuesAndStillPlans() {
        compose.setContent {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val running = app.kiro.protocol.ChatScreenState(chat = app.kiro.protocol.ChatState(running = true))
            KiroTheme { ChatScreen(Contacts.all.first(), running, Draft(text = "Noch eins"), MediaCache(ctx) { null }, actions) }
        }
        compose.onNodeWithContentDescription("In Warteschlange").performTouchInput { longClick() }
        assertEquals(listOf("schedule"), log)
    }

    // ---- the sheet ----

    private fun sheet(now: () -> Long = { noon }, onPick: (Long) -> Unit = { log += "pick:$it" }) = compose.setContent {
        KiroTheme { ScheduleSheet(title = "Senden planen an Kiro", preview = "Erinnere mich an den Zahnarzt", onPick = onPick, onDismiss = { log += "dismiss" }, now = now) }
    }

    @Test fun theSheetOffersTheShortcutsOfTheDayWithTheirTimes() {
        sheet()
        compose.onNodeWithText("Senden planen an Kiro").assertIsDisplayed()
        compose.onNodeWithText("Erinnere mich an den Zahnarzt").assertIsDisplayed()
        compose.onNodeWithText("In 1 Stunde").assertIsDisplayed()
        compose.onNodeWithText("heute 13:00").assertIsDisplayed()
        compose.onNodeWithText("Heute Abend").assertIsDisplayed()
        compose.onNodeWithText("heute 20:00").assertIsDisplayed()
        compose.onNodeWithText("Morgen früh").assertIsDisplayed()
        compose.onNodeWithText("morgen 08:00").assertIsDisplayed()
        assertTrue("8:00 today is over at noon", compose.onAllNodesWithText("Heute früh").fetchSemanticsNodes().isEmpty())
    }

    @Test fun aShortcutHandsOverItsMoment() {
        sheet()
        compose.onNodeWithText("Heute Abend").performClick()
        assertEquals(listOf("pick:${at(20, 0)}"), log)
    }

    @Test fun aShortcutThatBecamePastWhileTheSheetWasOpenIsRefusedWithTheReason() {
        var now = noon
        sheet(now = { now })
        now = at(13, 30) // the sheet stayed open: "in 1 Stunde" (13:00) is over
        compose.onNodeWithText("In 1 Stunde").performClick()
        compose.onNodeWithText(ScheduleText.PAST.text()).assertIsDisplayed()
        assertTrue("nothing was handed over", log.none { it.startsWith("pick") })
    }

    // ---- the planned message in the chat ----

    @Test fun aPlannedMessageShowsItsTextAndWhenItGoesOut() {
        // "morgen" is judged against the real clock (ChatScreen has no clock to inject), so the date must follow the real day too.
        val tomorrow20 = java.time.LocalDate.now(zone).plusDays(1).atTime(20, 0).atZone(zone).toInstant().toEpochMilli()
        chat(scheduled = listOf(msg("a", "Zahnarzt anrufen", tomorrow20)))
        compose.onNodeWithText("Zahnarzt anrufen").assertIsDisplayed()
        compose.onNodeWithText("geplant für morgen 20:00", substring = true).assertIsDisplayed()
    }

    @Test fun aPlannedMessageOffersChangeTimeSendNowEditAndDelete() {
        chat(scheduled = listOf(msg("a", "Eins", at(20, 0, 30))))
        compose.onNodeWithText("Eins").performClick()
        compose.onNodeWithText("Zeit ändern").assertIsDisplayed()
        compose.onNodeWithText("Jetzt senden").assertIsDisplayed()
        compose.onNodeWithText("Bearbeiten").assertIsDisplayed()
        compose.onNodeWithText("Löschen").assertIsDisplayed()
        compose.onNodeWithText("Löschen").performClick()
        assertEquals(listOf("delete:a"), log)
    }

    @Test fun theDotsOfAPlannedMessageOpenTheSameMenu() {
        chat(scheduled = listOf(msg("a", "Zwei", at(20, 0, 30))))
        compose.onNodeWithContentDescription("Nachrichten-Optionen").performClick()
        assertTrue(compose.onAllNodesWithText("Ganze Nachricht kopieren").fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithText("Zeit ändern").performClick()
        assertEquals(listOf("time:a"), log)
    }

    // ---- the overview ----

    private fun overview(items: List<ScheduledMessage>, sent: List<ScheduledOutcome> = emptyList(), exact: Boolean = true) = compose.setContent {
        KiroTheme {
            ScheduledScreen(
                items = items, sent = sent, exactAllowed = exact, now = noon,
                onBack = { log += "back" }, onChangeTime = { log += "time:$it" }, onSendNow = { log += "now:$it" },
                onEdit = { log += "edit:${it.id}" }, onDelete = { log += "delete:$it" }, onOpenChat = { log += "open:${it.id}" },
                onExactSettings = { log += "exact" },
            )
        }
    }

    @Test fun theOverviewListsEverythingPlannedAndTheLastSentOnes() {
        overview(
            items = listOf(msg("a", "Erste Nachricht", at(20, 0)), msg("b", "Zweite Nachricht", at(8, 0, 9))),
            sent = listOf(ScheduledOutcome("x", "default", "s1", "Alte Nachricht", at(8, 0), at(11, 0), late = true)),
        )
        compose.onNodeWithText("2 geplant").assertIsDisplayed()
        compose.onNodeWithText("Erste Nachricht").assertIsDisplayed()
        compose.onNodeWithText("Zweite Nachricht").assertIsDisplayed()
        compose.onNodeWithText("Zuletzt gesendet").assertIsDisplayed()
        compose.onNodeWithText("Alte Nachricht").assertIsDisplayed()
        compose.onNodeWithText("verspätet", substring = true).assertIsDisplayed()
    }

    @Test fun anEmptyOverviewSaysHowToPlan() {
        overview(emptyList())
        compose.onNodeWithText("Nichts geplant").assertIsDisplayed()
        compose.onNodeWithText("Halte den Senden-Knopf gedrückt", substring = true).assertIsDisplayed()
    }

    @Test fun theOverviewKeepsTheWayBackToTheExactAlarmQuestion() {
        overview(emptyList(), exact = false)
        compose.onNodeWithText("Auf die Minute genau: nicht erlaubt").assertIsDisplayed()
        compose.onNodeWithText("Erlauben").performClick()
        assertEquals(listOf("exact"), log)
    }

    @Test fun theActionsOfARowReachTheirHandlers() {
        overview(listOf(msg("a", "Nachricht", at(20, 0))))
        compose.onNodeWithText("Jetzt senden").performClick()
        compose.onNodeWithText("Bearbeiten").performClick()
        compose.onNodeWithText("Zeit ändern").performClick()
        compose.onNodeWithText("Löschen").performClick()
        assertEquals(listOf("now:a", "edit:a", "time:a", "delete:a"), log)
    }

    // ---- the one question about exact alarms ----

    @Test fun theExactAlarmQuestionHasTwoWaysOutAndSaysWhatItCosts() {
        compose.setContent { KiroTheme { ExactAlarmDialog(onAllow = { log += "allow" }, onWithout = { log += "without" }) } }
        compose.onNodeWithText("Auf die Minute genau senden?").assertIsDisplayed()
        compose.onNodeWithText("Ich frage nur dieses eine Mal", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Ohne Erlaubnis").performClick()
        assertEquals(listOf("without"), log)
    }
}
