package app.kiro

import app.kiro.protocol.verbatim
import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.PersistentCookieJar
import app.kiro.data.SecureBox
import app.kiro.data.Settings
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.ChatState
import app.kiro.protocol.PromptState
import app.kiro.ui.ChatActions
import app.kiro.ui.ChatScreen
import app.kiro.ui.KiroTheme
import app.kiro.ui.LoginScreen
import app.kiro.ui.PromptCard
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Reversible stand-in for the Keystore box (the real one needs a device). */
private class FakeBox : SecureBox {
    override fun seal(plain: String) = "x:" + plain.reversed()
    override fun open(blob: String): String? = blob.removePrefix("x:").reversed().takeIf { blob.startsWith("x:") }
}

private val noActions = ChatActions({}, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}, {}, {})

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmokeTest {
    /** The agent list is process-wide (0.10: the server's list): these tests are about the three agents of 0.9.x. */
    @org.junit.Before fun contactsOf0912() = Contacts.install(Contacts.LEGACY)

    @get:Rule val compose = createComposeRule()

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun loginScreenShowsFieldsAndPrefilledServer() {
        compose.setContent { KiroTheme { LoginScreen("http://100.64.0.1:9120", "", null) { _, _, _ -> null } } }
        compose.onNodeWithText("Anmelden").assertIsDisplayed()
        compose.onNodeWithText("http://100.64.0.1:9120").assertIsDisplayed()
    }

    @Test
    fun chatScreenRendersMarkdownToolsAndAnApprovalCard() {
        val items = listOf(
            ChatItem.User("u1", "Wie ist das Wetter?"),
            ChatItem.Tool("t1", "web_search", "Wetter Wien", app.kiro.protocol.ToolState.DONE),
            ChatItem.Assistant("a1", "Es ist **sonnig**.", streaming = false),
            ChatItem.Prompt("p1", "approval", 1, verbatim("Befehl ausführen?"), "rm -rf /tmp/x\nweil Test", listOf("once", "deny"), false, PromptState.OPEN),
        )
        val state = ChatScreenState(chat = ChatState(items = items), sessionId = "local-1")
        compose.setContent { KiroTheme { ChatScreen(Contacts.all.first(), state, app.kiro.Draft(), app.kiro.media.MediaCache(ctx) { null }, noActions) } }
        compose.onNodeWithText("Wie ist das Wetter?").assertIsDisplayed()
        compose.onNodeWithText("🔐 Befehl ausführen?").assertIsDisplayed()
        compose.onNodeWithText("Einmal erlauben").assertIsDisplayed()
        compose.onNodeWithText("Ablehnen").assertIsDisplayed()
    }

    @Test
    fun anAnsweredQuestionShowsItsTextNotTheInternalWrapper() {
        val items = listOf(
            ChatItem.Prompt("p2", "clarify", 1, verbatim("Welche Farbe?"), null, listOf("Blau", "Rot"), false, PromptState.ANSWERED, answer = "Blau"),
        )
        val state = ChatScreenState(chat = ChatState(items = items), sessionId = "local-1")
        compose.setContent { KiroTheme { ChatScreen(Contacts.all.first(), state, app.kiro.Draft(), app.kiro.media.MediaCache(ctx) { null }, noActions) } }
        compose.onNodeWithText("❓ Welche Farbe?").assertIsDisplayed()
        compose.onAllNodesWithText("Verbatim", substring = true).assertCountEquals(0)
    }

    @Test
    fun emptyChatInvitesToWrite() {
        compose.setContent { KiroTheme { ChatScreen(Contacts.all[1], ChatScreenState(), app.kiro.Draft(), app.kiro.media.MediaCache(ctx) { null }, noActions) } }
        compose.onNodeWithText("Nachricht an Willie").assertIsDisplayed()
    }

    // --- persistence: what the user keeps across app updates ---------------------------------------------------------

    @Test
    fun loginCookiesSurviveRestartButNotExpiry() {
        val prefs = ctx.getSharedPreferences("t_session", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        val url = "http://100.64.0.1:9120/".toHttpUrl()
        val box = FakeBox()
        val first = PersistentCookieJar(prefs, box)
        assertFalse(first.hasSession())
        first.saveFromResponse(
            url,
            listOf(
                Cookie.Builder().name("hermes_session_at").value("AT").domain("100.64.0.1").path("/").httpOnly().expiresAt(System.currentTimeMillis() + 3_600_000).build(),
                Cookie.Builder().name("hermes_session_rt").value("RT").domain("100.64.0.1").path("/").httpOnly().expiresAt(System.currentTimeMillis() + 86_400_000).build(),
            ),
        )
        // "App update": a brand-new jar over the same storage.
        val second = PersistentCookieJar(prefs, box)
        assertTrue(second.hasSession())
        assertEquals(setOf("hermes_session_at", "hermes_session_rt"), second.loadForRequest(url).map { it.name }.toSet())
        assertFalse("cookie values must not sit in plain text", prefs.all.values.joinToString().contains("AT\""))
        second.clear()
        assertFalse(PersistentCookieJar(prefs, box).hasSession())
    }

    @Test
    fun anUnreadableSealedBlobMeansSignedOutNotACrash() {
        val prefs = ctx.getSharedPreferences("t_session2", Context.MODE_PRIVATE)
        prefs.edit().putString("cookies", "garbage").commit()
        assertFalse(PersistentCookieJar(prefs, FakeBox()).hasSession())
    }

    @Test
    fun settingsSurviveReopen() {
        val a = Settings(ctx)
        a.serverUrl = "http://100.64.0.1:9120"
        a.username = "alex"
        a.lockEnabled = true
        a.setLastSession("willie", "local-abc")
        val b = Settings(ctx)
        assertEquals("http://100.64.0.1:9120", b.serverUrl)
        assertEquals("alex", b.username)
        assertTrue(b.lockEnabled)
        assertEquals("local-abc", b.lastSession("willie"))
        assertNull(b.lastSession("batman"))
    }
}
