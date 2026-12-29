package app.kiro.ui

import app.kiro.ui.settings.AssistSettingsUi
import app.kiro.ui.settings.ChatDisplaySettingsUi
import app.kiro.ui.settings.SettingsDest
import app.kiro.ui.settings.SettingsScreen
import app.kiro.ui.settings.WakeSettingsUi

import app.kiro.protocol.verbatim
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import app.kiro.Contacts
import app.kiro.Draft
import app.kiro.data.Settings
import app.kiro.media.MediaCache
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.ChatState
import app.kiro.protocol.PromptState
import app.kiro.protocol.ToolState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private val noActions = ChatActions({}, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}, {}, {})

/** 0.7.2: the tool chips in the chat can be switched off (default) without hiding anything else. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h1100dp-xxhdpi")
class ToolCallsUiTest {
    /** The agent list is process-wide (0.10: the server's list): these tests are about the three agents of 0.9.x. */
    @org.junit.Before fun contactsOf0912() = Contacts.install(Contacts.LEGACY)

    @get:Rule val compose = createComposeRule()

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun shown(t: String) = compose.onAllNodesWithText(t, substring = true).fetchSemanticsNodes().isNotEmpty()

    private val items = listOf(
        ChatItem.User("u1", "Wie ist das Wetter?"),
        ChatItem.Tool("t1", "web_search", "Wetter Wien", ToolState.DONE),
        ChatItem.Assistant("a1", "Es ist sonnig.", streaming = false),
        ChatItem.System("s1", null, verbatim("Verbindung verloren"), true),
        ChatItem.Prompt("p1", "approval", 1, verbatim("Befehl ausführen?"), "ls", listOf("once", "deny"), false, PromptState.OPEN),
    )

    @Test
    fun theSettingIsOffByDefaultAndIsKept() {
        val prefs = ctx.getSharedPreferences("t_toolcalls", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        val a = Settings(prefs)
        assertFalse(a.showToolCalls)
        a.showToolCalls = true
        assertTrue(Settings(prefs).showToolCalls)
        a.showToolCalls = false
        assertFalse(Settings(prefs).showToolCalls)
    }

    @Test
    fun offHidesOnlyTheChips() {
        val state = ChatScreenState(chat = ChatState(items = items), sessionId = "local-1")
        compose.setContent { KiroTheme { ChatScreen(Contacts.all.first(), state, Draft(), MediaCache(ctx) { null }, noActions) } }
        assertFalse(shown("web_search"))
        assertTrue(shown("Wie ist das Wetter?"))
        assertTrue(shown("Es ist sonnig."))
        assertTrue(shown("Verbindung verloren"))
        assertTrue(shown("Befehl ausführen?"))
        assertTrue(shown("Einmal erlauben"))
    }

    @Test
    fun onShowsTheChips() {
        val state = ChatScreenState(chat = ChatState(items = items), sessionId = "local-1")
        compose.setContent { KiroTheme { ChatScreen(Contacts.all.first(), state, Draft(), MediaCache(ctx) { null }, noActions, showToolCalls = true) } }
        assertTrue(shown("web_search"))
        assertTrue(shown("Es ist sonnig."))
    }

    @Test
    fun flippingTheSwitchChangesAnOpenChatAtOnce() {
        val on = mutableStateOf(false)
        val state = ChatScreenState(chat = ChatState(items = items), sessionId = "local-1")
        compose.setContent { KiroTheme { ChatScreen(Contacts.all.first(), state, Draft(), MediaCache(ctx) { null }, noActions, showToolCalls = on.value) } }
        assertFalse(shown("web_search"))
        compose.runOnIdle { on.value = true }
        compose.waitForIdle()
        assertTrue(shown("web_search"))
        compose.runOnIdle { on.value = false }
        compose.waitForIdle()
        assertFalse(shown("web_search"))
        assertTrue(shown("Es ist sonnig."))
    }

    @Test
    fun aServerNoticeAndItsReplyStayQuietUntilOptedIn() {
        val show = mutableStateOf(false)
        val chatItems = items + listOf(
            ChatItem.Notice("n", verbatim("Synthetic completion")),
            ChatItem.Assistant("n-answer", "Internal response", streaming = true, notice = true),
        )
        val state = ChatScreenState(chat = ChatState(items = chatItems, running = true, noticeTurn = true), sessionId = "local-1")
        compose.setContent { KiroTheme { ChatScreen(Contacts.all.first(), state, Draft(), MediaCache(ctx) { null }, noActions, showServerNotices = show.value) } }
        assertFalse(shown("Synthetic completion"))
        assertFalse(shown("Internal response"))
        assertTrue(shown("Befehl ausführen?"))
        assertTrue(shown("Verbindung verloren"))
        compose.runOnIdle { show.value = true }
        compose.waitForIdle()
        assertTrue(shown("Synthetic completion"))
        assertTrue(shown("Internal response"))
        assertFalse(shown("web_search"))
    }

    @Test
    fun aRunningChatWithOnlyHiddenToolsIsNotShownAsEmpty() {
        val only = listOf(ChatItem.Tool("t1", "terminal", null, ToolState.RUNNING))
        val state = ChatScreenState(chat = ChatState(items = only, running = true), sessionId = "local-1")
        compose.setContent { KiroTheme { ChatScreen(Contacts.all[1], state, Draft(), MediaCache(ctx) { null }, noActions) } }
        assertFalse(shown("terminal"))
        assertFalse(shown("Schreib etwas, um ein neues Gespräch zu beginnen."))
    }

    @Test
    fun theSettingsSwitchReportsTheChoice() {
        val log = mutableListOf<Boolean>()
        compose.setContent {
            KiroTheme {
                SettingsScreen("http://x", "u", true, true, "0.7.2", {}, {}, {}, chat = ChatDisplaySettingsUi(false, { log += it }), startAt = SettingsDest.Chat)
            }
        }
        assertTrue(shown("Werkzeug-Aufrufe anzeigen"))
        // the chat page holds two switches since 0.14.4: the tool chips and the server notices
        val switches = compose.onAllNodes(isToggleable())
        assertEquals(2, switches.fetchSemanticsNodes().size)
        assertTrue(shown("Server-Mitteilungen"))
        switches[0].assertIsOff().performClick()
        assertEquals(listOf(true), log)
    }
}
