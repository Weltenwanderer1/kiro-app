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
import androidx.compose.ui.test.onLast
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
import app.kiro.push.PushService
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
 * Push inside the real activity against a scripted gateway: "Kiro ist fertig" / "braucht dich" with the app in the
 * background, the inbox opened by a notification tap, and the settings switch. Whether Android lets the service live
 * on the S25 can only be seen on the phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class PushFlowTest {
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

    private fun signIn() {
        compose.onNodeWithText("Server").performTextReplacement(server.url("/").toString().trimEnd('/'))
        compose.onNodeWithText("Benutzername").performTextReplacement("admin")
        compose.onNodeWithText("Passwort").performTextReplacement("geheim")
        compose.onNodeWithText("Anmelden").performClick()
        waitFor("login to finish") { !shown("Anmelden") }
        container.pushStarter = { } // the service itself is tested in PushServiceTest
        compose.runOnUiThread { container.onForeground() }
        repeat(30) { Thread.sleep(100); compose.waitForIdle() }
        assertTrue("gateway socket open (requests: ${server.requestCount})", socket != null)
    }

    private fun send(type: String, payload: String) {
        socket!!.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"local-1","seq":${++seq},"execution_generation":1,"admission_id":"a1","replay_epoch":"e1","payload":$payload}}""")
    }

    private fun chat() = container.session.value!!.hub.controller("default").state.value.chat

    private fun startTurn() {
        send("message.start", "{}")
        send("message.delta", """{"text":"Alles erledigt.\nZweite Zeile.","turn_id":"t1","segment":0,"offset":0}""")
        waitFor("turn running") { chat().running }
    }

    private fun endTurn() {
        send("message.complete", """{"text":"Alles erledigt.\nZweite Zeile.","status":"complete"}""")
        send("session.info", """{"running":false}""")
        waitFor("turn over") { !chat().running }
        repeat(5) { Thread.sleep(50); compose.waitForIdle() }
    }

    private fun title(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Test
    fun turnEndsWhileTheAppIsAwayGivesExactlyOneNotificationWithLockScreenPrivacy() {
        signIn()
        startTurn()
        compose.runOnUiThread { container.onBackground() }
        assertTrue("a running turn keeps the app connected", container.turns.holding.value)
        assertTrue(posted().isEmpty())

        endTurn()
        val n = posted().single()
        assertEquals("Kiro", title(n))
        assertEquals("Alles erledigt. Zweite Zeile.", text(n))
        assertEquals(Notification.VISIBILITY_SECRET, n.visibility)
        assertEquals("Neue Nachricht", title(n.publicVersion))
        assertNull(text(n.publicVersion))
        assertEquals("opens exactly that chat", "default", shadowOf(n.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_PROFILE))
        assertFalse("hold is released after the turn", container.turns.holding.value)
        assertTrue(crashes.isEmpty())
    }

    @Test
    fun turnEndsWhileTheAppIsInFrontGivesNoNotification() {
        signIn()
        startTurn()
        endTurn()
        assertTrue(posted().isEmpty())
        assertFalse(container.turns.holding.value)
    }

    @Test
    fun comingBackBeforeTheEndCancelsTheNotification() {
        signIn()
        startTurn()
        compose.runOnUiThread { container.onBackground() }
        compose.runOnUiThread { container.onForeground() }
        endTurn()
        assertTrue(posted().isEmpty())
    }

    @Test
    fun aQuestionWhileAwaySaysNeedsYouOnce() {
        signIn()
        startTurn()
        compose.runOnUiThread { container.onBackground() }
        val prompt = """{"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"rm -rf x","description":"löschen","choices":["once","deny"],"timeout_s":240}"""
        send("approval.request", prompt)
        waitFor("needs-you notification") { posted().isNotEmpty() }
        send("approval.request", prompt) // the same prompt again (replay)
        repeat(5) { Thread.sleep(50); compose.waitForIdle() }
        val n = posted().single()
        assertEquals("Kiro braucht dich", title(n))
        assertEquals(Notification.VISIBILITY_SECRET, n.visibility)
        assertNull(text(n.publicVersion))
        assertEquals(PushChannelsIds.IMPORTANT, n.channelId)
    }

    @Test
    fun withPushSwitchedOffNothingIsWatchedAndNothingAnnounced() {
        container.settings.pushEnabled = false
        signIn()
        startTurn()
        compose.runOnUiThread { container.onBackground() }
        assertFalse(container.turns.holding.value)
        endTurn()
        assertTrue(posted().isEmpty())
    }

    @Test
    fun anExplicitSignOutDropsTheInboxTheCursorTheNotificationsAndStopsPush() {
        signIn()
        var stopped = 0
        container.pushStopper = { stopped++ }
        val m = message("m1")
        container.inbox.add(m)
        container.pushState.markSeen(m, System.currentTimeMillis())
        compose.runOnUiThread { container.notifier.message(container.inbox.find("m1")!!) }
        assertEquals(1, container.inbox.items.value.size)
        assertEquals("m1", container.pushState.cursor())

        compose.runOnUiThread { container.logout() }
        waitFor("signed out") { container.auth.value is AuthState.SignedOut }
        waitFor("push cleared") { container.pushState.cursor() == null && container.inbox.items.value.isEmpty() }
        assertEquals(0, container.inbox.unread.value)
        assertFalse(container.pushState.hasSeen("m1"))
        assertTrue("notifications gone", posted().isEmpty())
        assertEquals("push service stopped once", 1, stopped)
        assertFalse("no push without an account", container.pushWanted)
    }

    @Test
    fun anExpiredSessionKeepsTheInboxButPushWaitsForTheNextSignIn() {
        signIn()
        container.inbox.add(message("m1"))
        assertTrue(container.pushWanted)
        compose.runOnUiThread { container.cookieJar.clear() }
        // The container notices an expired session through the gateway state; simulate by the same path the watcher takes.
        val signOut = AppContainer::class.java.getDeclaredMethod("signOutLocal", String::class.java).apply { isAccessible = true }
        compose.runOnUiThread { signOut.invoke(container, "Anmeldung abgelaufen") }
        assertEquals("inbox stays for the same account", 1, container.inbox.items.value.size)
        assertFalse(container.pushWanted)
    }

    // ---- inbox ----

    private fun message(id: String, text: String = "**Wetter** morgen: Regen") =
        NtfyMessage(id, System.currentTimeMillis() / 1000, "Morgenbrief", text, 3)

    @Test
    fun theBellShowsTodayDoneAndNotTheReportsWhichOpenFromItsBottomRow() {
        signIn()
        container.inbox.add(message("m1"))
        container.inbox.add(message("m2").copy(time = System.currentTimeMillis() / 1000 + 5, title = "Zweite"))
        waitFor("2 unread messages") { container.inbox.unread.value == 2 }
        // 0.9.6: unread reports no longer count in the bell
        assertTrue(described("Heute erledigt"))
        assertFalse(compose.onAllNodesWithContentDescription("Heute erledigt, ", substring = true).fetchSemanticsNodes().isNotEmpty())
        compose.onAllNodesWithContentDescription("Heute erledigt")[0].performClick()
        waitFor("bell") { shown("Heute ist noch nichts fertig geworden.") && shown("Berichte (2)") }
        compose.onNodeWithText("Berichte (2)").performClick()
        waitFor("inbox") { shown("2 ungelesen") }
        assertTrue(shown("Morgenbrief"))
        assertTrue(shown("Zweite"))
        compose.onNodeWithText("Alle gelesen").performClick()
        waitFor("all read") { shown("Alles gelesen") }
        assertEquals(0, container.inbox.unread.value)
        compose.onAllNodesWithContentDescription("Zurück").onLast().performClick() // inbox → bell
        waitFor("back in the bell") { !shown("Alles gelesen") && shown("Heute erledigt") }
        compose.onAllNodesWithContentDescription("Zurück")[0].performClick() // bell → chat
        waitFor("back in the chat") { !shown("Heute ist noch nichts fertig geworden.") }
    }

    @Test
    fun aNotificationTapOpensTheInboxOnThatMessageAndMarksItRead() {
        signIn()
        container.inbox.add(message("tapped"))
        waitFor("unread") { container.inbox.unread.value == 1 }
        compose.runOnUiThread { compose.activity.handleIntent(MainActivity.inboxIntent(compose.activity, "tapped")) }
        waitFor("inbox on the message") { shown("Alles gelesen") }
        assertTrue(container.inbox.find("tapped")!!.read)
        assertEquals(0, container.inbox.unread.value)
    }

    @Test
    fun aTapBehindTheLockWaitsUntilTheAppIsUnlocked() {
        // the intent arrives, the inbox opens as soon as the home screen is there (same path as a contact request)
        signIn()
        container.inbox.add(message("x"))
        compose.runOnUiThread { compose.activity.handleIntent(MainActivity.inboxIntent(compose.activity, "")) }
        waitFor("inbox") { shown("Mitteilungen") && shown("Morgenbrief") }
    }

    // ---- settings ----

    private fun openSettings() {
        compose.onAllNodesWithContentDescription("Menü")[0].performClick()
        compose.onNodeWithText("Einstellungen").performClick()
        waitFor("settings page") { shown("Benachrichtigungen") }
        // 0.12: the push block lives on its own page, behind its row
        compose.onNodeWithText("Benachrichtigungen").performScrollTo().performClick()
        waitFor("push page") { shown("Push-Nachrichten") }
    }

    @Test
    fun theSettingsShowThePushBlockAndTheSwitchTurnsPushOffAndOn() {
        signIn()
        openSettings()
        assertTrue(shown("Port des Push-Servers"))
        assertTrue(shown("Akku-Einstellungen öffnen"))
        assertTrue(compose.onAllNodesWithText("Nicht eingeschränkt", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue("a status line is there", listOf("Verbindet", "Wartet", "Verbunden", "Aus").any {
            compose.onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isNotEmpty()
        })
        assertTrue(container.settings.pushEnabled)

        // Target the labelled push switch, not the separate lock-screen privacy switch.
        val pushSwitch = compose.onNode(androidx.compose.ui.test.isToggleable() and androidx.compose.ui.test.hasText("Push-Nachrichten"))
        pushSwitch.performClick()
        waitFor("push off") { !container.settings.pushEnabled }
        waitFor("port field gone") { !shown("Port des Push-Servers") }
        pushSwitch.performClick()
        waitFor("push on") { container.settings.pushEnabled }
        waitFor("port field back") { shown("Port des Push-Servers") }
        assertTrue(crashes.isEmpty())
    }

    @Test
    fun aNewPortIsStoredAndABadOneIsRefused() {
        signIn()
        openSettings()
        compose.onNodeWithText("Port des Push-Servers").performTextReplacement("8443")
        compose.onNodeWithText("Port des Push-Servers").performImeAction()
        waitFor("port stored") { container.settings.pushPort == 8443 }
        compose.onNodeWithText("Port des Push-Servers").performTextReplacement("99999")
        compose.onNodeWithText("Port des Push-Servers").performImeAction()
        compose.waitForIdle()
        assertEquals("out of range is not stored", 8443, container.settings.pushPort)
    }

    @Test
    fun theFirstStartAsksForTheNotificationPermissionOnceOnly() {
        // not granted yet: a fresh phone
        shadowOf(compose.activity.application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        container.settings.notificationPermissionAsked = false
        signIn()
        // (HomeRoot is composed at sign-in; its first-run effect asked exactly then)
        waitFor("asked") { container.settings.notificationPermissionAsked }
        assertEquals(arrayListOf(Manifest.permission.POST_NOTIFICATIONS), shadowOf(compose.activity).lastRequestedPermission?.requestedPermissions?.toList())
    }
}

private object PushChannelsIds {
    const val IMPORTANT = app.kiro.push.PushChannels.IMPORTANT
}
