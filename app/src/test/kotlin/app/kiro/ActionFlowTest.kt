package app.kiro

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToString
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.Settings
import app.kiro.push.NtfyMessage
import app.kiro.actions.ActionFixtures
import app.kiro.actions.ActionStatus
import app.kiro.actions.ActionReceiver
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.util.Collections

/**
 * Phone actions inside the real activity against a scripted gateway: the app in front, away, the dialog, the
 * confirmation line, the inbox status and the settings. What the S25 does with the intents (Samsung clock, maps, dialer)
 * can only be seen on the phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class ActionFlowTest {
    private val server = MockWebServer()
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
    @Volatile private var socket: WebSocket? = null
    private var seq = 0

    init {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
        Settings(ctx).as0912Owner().apply {
            setLastSession("default", "local-1")
            selectedContact = "default"
            lockEnabled = false
        }
        shadowOf(ctx as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val resumeJson = """{"session_id":"local-1","stored_session_id":"local-1","messages":[],"message_count":0,"running":false,
        "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub1","revision":1,"execution_generation":1,
        "pending":[],"prompts":[],"info":{"provider":"claude-subscription-directsdk-experimental","model":"claude-sonnet-5-5[1m]"}}"""

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path!!.substringBefore('?')) {
                "/api/auth/providers" -> json("""{"providers":[{"name":"basic","display_name":"Username & Password","supports_password":true}]}""")
                "/auth/password-login" -> json("""{"ok":true}""")
                    .addHeader("Set-Cookie", "hermes_session_at=abc; Path=/; HttpOnly; SameSite=Lax; Max-Age=43200")
                    .addHeader("Set-Cookie", "hermes_session_rt=def; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000")
                "/api/auth/me" -> json("""{"user":"admin"}""")
                "/api/auth/ws-ticket" -> json("""{"ticket":"tk","ttl_seconds":30}""")
                "/api/ws" -> MockResponse().withWebSocketUpgrade(gateway())
                else -> json("{}")
            }
        }
        server.start()
    }

    private fun gateway() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
            val method = Regex("\"method\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            val result = when (method) {
                "client.capabilities" -> """{"server_requests":["approval","clarify"]}"""
                "session.list" -> """{"sessions":[]}"""
                "model.options" -> """{"provider":"x","model":"y","providers":[]}"""
                "session.resume" -> resumeJson
                "session.transcript" -> """{"rows":[]}"""
                else -> "{}"
            }
            webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }
    }

    @After fun tearDown() {
        container.push.stop()
        server.shutdown()
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun described(desc: String) = compose.onAllNodesWithContentDescription(desc).fetchSemanticsNodes().isNotEmpty()
    private val container get() = (compose.activity.application as KiroApplication).container
    private val nm get() = compose.activity.getSystemService(NotificationManager::class.java)
    private fun posted(): List<Notification> = shadowOf(nm).allNotifications

    private fun waitFor(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
        try {
            compose.waitUntil(timeoutMs) { crashes.isNotEmpty() || cond() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("timeout waiting for $what; UI: ${runCatching { compose.onRoot().printToString(1800) }.getOrElse { it.toString() }}", e)
        }
        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
    }

    /** [actions]: the server's "Phone actions allowed" switch. A newly added server has it off (0.11), so these flows turn it on. */
    private fun signIn(actions: Boolean = true) {
        compose.onNodeWithText("Server").performTextReplacement(server.url("/").toString().trimEnd('/'))
        compose.onNodeWithText("Benutzername").performTextReplacement("admin")
        compose.onNodeWithText("Passwort").performTextReplacement("geheim")
        compose.onNodeWithText("Anmelden").performClick()
        waitFor("login to finish") { !shown("Anmelden") && container.auth.value == AuthState.SignedIn }
        container.setPhoneActions(container.activeId, actions)
        container.pushStarter = { } // the service itself is tested in PushServiceTest
        compose.runOnUiThread { container.onForeground() }
        repeat(30) { Thread.sleep(100); compose.waitForIdle() }
        assertTrue("gateway socket open (requests: ${server.requestCount})", socket != null)
    }

    private fun title(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private fun act(raw: String, id: String = "n-${++seq}") = compose.runOnUiThread { container.actions.handle(ActionFixtures.message(id, raw, time = System.currentTimeMillis() / 1000)) }

    /** The fixtures carry the server time of the day they were recorded; for the flow they get a fresh clock. */
    private fun fresh(type: String, params: String, id: String = "f-${++seq}") =
        ActionFixtures.make(type, params, id = id, expires = System.currentTimeMillis() / 1000 + 300)

    private val phoneApp get() = compose.activity.application as Application
    private fun nextStarted() = shadowOf(phoneApp).nextStartedActivity

    @Test
    fun aHarmlessActionWithTheAppInFrontRunsAtOnceAndSaysSo() {
        signIn()
        act(fresh("timer", """{"seconds": 600, "label": "Nudeln"}"""))
        waitFor("the confirmation line") { shown("⏱ Timer 10 min „Nudeln“ gestellt") }
        assertEquals(android.provider.AlarmClock.ACTION_SET_TIMER, nextStarted()?.action)
        assertTrue(posted().isEmpty())
        assertEquals(ActionStatus.Done.code, container.inbox.items.value.single().status)
        assertTrue(crashes.isEmpty())
    }

    @Test
    fun aDialQuestionAsksInADialogAndOnlyTheYesOpensTheDialer() {
        signIn()
        act(fresh("dial", """{"number": "+43 1 234567"}"""))
        waitFor("the dialog") { shown("Kiro möchte etwas tun") }
        assertTrue(shown("Das Wählfeld mit +43 1 234567 öffnen (es wird nicht angerufen)"))
        assertNull("nothing started before the yes", nextStarted())
        compose.onNodeWithText("Ausführen").performClick()
        waitFor("dialog gone") { !shown("Kiro möchte etwas tun") }
        val i = nextStarted()
        assertEquals(android.content.Intent.ACTION_DIAL, i?.action)
        assertEquals("tel", i?.data?.scheme)
        assertEquals(ActionStatus.Done.code, container.inbox.items.value.single().status)
    }

    @Test
    fun aDeclinedQuestionRunsNothing() {
        signIn()
        act(fresh("sms_draft", """{"to": "+436641234567", "text": "Hallo"}"""))
        waitFor("the dialog") { shown("Kiro möchte etwas tun") }
        assertTrue(compose.onAllNodesWithText("„Hallo“", substring = true).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithText("Ablehnen").performClick()
        waitFor("dialog gone") { !shown("Kiro möchte etwas tun") }
        assertNull(nextStarted())
        assertEquals(ActionStatus.Declined.code, container.inbox.items.value.single().status)
    }

    @Test
    fun withTheAppAwayAHarmlessTimerWaitsBehindAPrivateNotificationAndOnlyItsButtonRunsIt() {
        signIn()
        compose.runOnUiThread { container.onBackground() }
        act(fresh("timer", """{"seconds": 60, "label": "Geheim"}"""))
        waitFor("the notification") { posted().isNotEmpty() }
        val n = posted().single()
        assertEquals(app.kiro.push.PushChannels.ACTIONS, n.channelId)
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals("Kiro hat eine Aktion", title(n.publicVersion))
        assertNull(text(n.publicVersion))
        assertNull("nothing is started from the background", nextStarted())
        assertEquals(ActionStatus.Pending.code, container.inbox.items.value.single().status)
        // the button: the see-through activity with the message, the same path as a tap
        val run = shadowOf(n.actions.first().actionIntent).savedIntent
        val a = org.robolectric.Robolectric.buildActivity(app.kiro.actions.ActionActivity::class.java, run).setup()
        assertEquals(android.provider.AlarmClock.ACTION_SET_TIMER, shadowOf(a.get()).nextStartedActivity?.action)
        assertEquals(ActionStatus.Done.code, container.inbox.items.value.single().status)
        assertTrue("notification is gone after it ran", posted().isEmpty())
    }

    @Test
    fun theDialogGoingAwayWithTheAppBecomesANotificationWithBothButtons() {
        signIn()
        act(fresh("open_url", """{"url": "https://example.org/x"}"""))
        waitFor("the dialog") { shown("Kiro möchte etwas tun") }
        compose.runOnUiThread { container.onBackground() }
        waitFor("the notification") { posted().isNotEmpty() }
        assertEquals(listOf("Ausführen", "Ablehnen"), posted().single().actions.map { it.title.toString() })
        assertNull(nextStarted())
        // decline from the notification
        val decline = shadowOf(posted().single().actions[1].actionIntent).savedIntent
        compose.runOnUiThread { ActionReceiver().onReceive(phoneApp, decline) }
        compose.waitForIdle()
        waitFor("declined") { container.inbox.items.value.single().status == ActionStatus.Declined.code }
        assertNull(nextStarted())
    }

    /** 0.9.6: the bell shows „Heute erledigt“; the messages (reports, phone actions) are behind its bottom row „Berichte (n)“. */
    private fun openReports() {
        compose.onAllNodesWithContentDescription("Heute erledigt", substring = true)[0].performClick()
        waitFor("bell open") { shown("Heute ist noch nichts fertig geworden.") }
        compose.onNodeWithText("Berichte (", substring = true).performClick()
    }

    @Test
    fun withActionsOffNothingRunsAndNothingIsLeftBehind() {
        signIn(actions = false)
        act(fresh("timer", """{"seconds": 60, "label": ""}"""))
        act(fresh("dial", """{"number": "112"}"""))
        compose.waitForIdle()
        assertNull(nextStarted())
        assertFalse(shown("Kiro möchte etwas tun"))
        // 0.11: an action from a server without permission is dropped silently - no inbox entry, no notification.
        assertTrue(container.inbox.items.value.isEmpty())
        assertTrue(posted().isEmpty())
    }

    @Test
    fun theInboxShowsHowEachActionEnded() {
        signIn()
        act(fresh("media", """{"cmd": "pause"}"""))
        act(ActionFixtures.make("timer", """{"seconds": 60, "label": ""}""", id = "old", expires = 1_000L)) // long expired
        act("{kaputt")
        assertEquals(setOf("done", "expired", "invalid"), container.inbox.items.value.map { it.status }.toSet())
        openReports()
        waitFor("inbox open") { shown("Mitteilungen") }
        waitFor("label Abgelaufen") { shown("Abgelaufen") }
        assertTrue(shown("Ausgeführt"))
        assertTrue(shown("Ungültig"))
        assertTrue(crashes.isEmpty())
    }

    @Test
    fun theSettingsBlockHasTheTwoSwitchesAndTheDndHint() {
        signIn()
        compose.onAllNodesWithContentDescription("Menü")[0].performClick()
        compose.onNodeWithText("Einstellungen").performClick()
        waitFor("settings page") { shown("Benachrichtigungen") }
        // 0.12: the phone actions live on their own page, behind their row
        compose.onNodeWithText("Handy-Aktionen erlauben").performScrollTo().performClick()
        waitFor("actions page") { shown("Harmlose Aktionen direkt ausführen") }
        assertTrue(shown("Harmlose Aktionen direkt ausführen"))
        assertTrue("no access yet: the hint with the button", shown("„Nicht stören“-Zugriff erlauben"))
        assertTrue(container.settings.actionsEnabled && container.settings.actionsDirect)
        val toggles = compose.onAllNodes(androidx.compose.ui.test.isToggleable())
        // order on this page: actions, direct
        toggles[1].performScrollTo().performClick()
        waitFor("direct off") { !container.settings.actionsDirect }
        toggles[0].performScrollTo().performClick()
        waitFor("actions off") { !container.settings.actionsEnabled }
        waitFor("direct switch gone") { !shown("Harmlose Aktionen direkt ausführen") }
    }

    @Test
    fun signingOutForgetsTheQuestionsAndTheIds() {
        signIn()
        act(fresh("dial", """{"number": "112"}""", id = "same"))
        waitFor("the dialog") { shown("Kiro möchte etwas tun") }
        compose.runOnUiThread { container.logout() }
        waitFor("signed out") { container.auth.value is AuthState.SignedOut }
        assertTrue(container.actions.asks.value.isEmpty())
        assertTrue(container.inbox.items.value.isEmpty())
    }
}
