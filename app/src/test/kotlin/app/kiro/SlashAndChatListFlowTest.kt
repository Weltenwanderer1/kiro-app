package app.kiro

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.swipe
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.Settings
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
 * "/" commands and the "Gespräche" list end to end: the real activity against a scripted gateway (shapes as recorded in
 * spike/fixtures/canonical 14–21; the protocol tests replay the recordings themselves).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class SlashAndChatListFlowTest {
    private val server = MockWebServer()
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
    private val rpc = Collections.synchronizedList(mutableListOf<String>())
    private val http = Collections.synchronizedList(mutableListOf<String>())
    private val sockets = Collections.synchronizedList(mutableListOf<WebSocket>())

    /** After `/restart` the gateway refuses new sockets for a moment, like a process that is starting up. */
    @Volatile private var downUntil = 0L

    init {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
        Settings(ctx).as0912Owner().apply {
            setLastSession("default", "local-1")
            lockEnabled = false
        }
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val resumeJson = """{"session_id":"local-1","stored_session_id":"local-1","messages":[],"message_count":0,"running":false,
        "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub1","revision":1,"execution_generation":1,
        "pending":[],"prompts":[],"info":{"provider":"mistral","model":"mistral-small-latest"}}"""

    private val catalogJson = """{"pairs":[["/plan","Write a plan (usage: /plan [task])"],["/title","Set a title"],["/queue","Queue a prompt"],["/new","Start a new session"]],
        "canon":{"/reset":"/new","/plan":"/plan"},
        "commands":{"/plan":{"argument_mode":"text","desktop":null,"slash_exec":true},"/title":{"argument_mode":"text","desktop":null,"slash_exec":true},
          "/queue":{"argument_mode":"text","desktop":null,"slash_exec":false},"/new":{"argument_mode":"text","desktop":null,"slash_exec":false},
          "/status":{"argument_mode":null,"desktop":null,"slash_exec":true},"/restart":{"argument_mode":null,"desktop":"messaging","slash_exec":false}},
        "categories":[],"skills":{},"skill_count":0}"""

    private fun row(id: String, title: String, source: String, at: Int, running: Boolean = false) =
        """{"id":"$id","session_id":"$id","title":"$title","source":"$source","started_at":$at.0,"last_active_at":$at.0,"message_count":4,"running":$running,"preview":"p","last_reply":"Antwort $title"}"""

    private val sessionList = """{"sessions":[${row("local-1", "Mein Chat", "gui", 300)},${row("tg-1", "Einkaufsliste", "telegram", 200)},""" +
        """${row("cron-1", "Morgenbrief", "cron", 250)},${row("local-2", "Reise", "local", 100, running = true)}],"scope":"stored","next_cursor":null}"""

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                http += "${request.method} $path"
                return when (path) {
                    "/api/auth/providers" -> json("""{"providers":[{"name":"basic","display_name":"Username & Password","supports_password":true}]}""")
                    "/auth/password-login" -> json("""{"ok":true}""")
                        .addHeader("Set-Cookie", "hermes_session_at=abc; Path=/; HttpOnly; SameSite=Lax; Max-Age=43200")
                        .addHeader("Set-Cookie", "hermes_session_rt=def; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000")
                    "/api/auth/me" -> json("""{"user":"admin"}""")
                    "/api/auth/ws-ticket" -> json("""{"ticket":"tk","ttl_seconds":30}""")
                    "/api/gateway/restart" -> {
                        // The gateway goes down: sockets close, new ones are refused for a moment.
                        downUntil = System.currentTimeMillis() + 2_500
                        Thread { Thread.sleep(150); synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close(1001, "restart") } } }.start()
                        json("""{"ok":true,"pid":1,"name":"gateway-restart"}""")
                    }
                    "/api/ws" -> if (System.currentTimeMillis() < downUntil) MockResponse().setResponseCode(503) else MockResponse().withWebSocketUpgrade(gateway())
                    else -> json("{}")
                }
            }
        }
        server.start()
    }

    private fun gateway() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            sockets += webSocket
            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
            val method = Regex("\"method\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            rpc += text
            val result: String = when (method) {
                "client.capabilities" -> """{"server_requests":["approval","clarify"]}"""
                "session.list" -> sessionList
                "commands.catalog" -> catalogJson
                "slash.exec" -> when {
                    "\"command\":\"/status\"" in text -> """{"type":"exec","output":"📊 **Hermes Gateway Status**\n\nAlles ruhig"}"""
                    else -> {
                        webSocket.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":4001,"message":"unsupported_command","data":{"reason":"unsupported_command"}}}""")
                        return
                    }
                }
                "session.resume" -> resumeJson
                "session.create" -> resumeJson
                "session.transcript" -> """{"rows":[]}"""
                "prompt.submit" -> """{"admission_id":"a1","status":"queued","sequence":1}"""
                else -> "{}"
            }
            webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun shown(text: String, sub: Boolean = false) = compose.onAllNodesWithText(text, substring = sub).fetchSemanticsNodes().isNotEmpty()
    private fun calls(method: String) = synchronized(rpc) { rpc.filter { "\"method\":\"$method\"" in it } }
    private fun field() = compose.onNode(hasSetTextAction())

    private fun waitFor(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
        try {
            // The main looper is paused under Robolectric and waitUntil does not run it: a condition that only reads the scripted
            // gateway (not the UI) would never let a reply that resumes on Dispatchers.Main through. Run what is due on each check.
            compose.waitUntil(timeoutMs) { shadowOf(android.os.Looper.getMainLooper()).idle(); crashes.isNotEmpty() || cond() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(
                "timeout waiting for $what; rpc so far: ${synchronized(rpc) { rpc.map { it.take(80) } }}; http: ${synchronized(http) { http.toList() }}\n" +
                    "UI: ${runCatching { compose.onRoot().printToString(2200) }.getOrElse { it.toString() }}",
                e,
            )
        }
        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
    }

    private fun signInAndConnect() {
        compose.onNodeWithText("Server").performTextReplacement(server.url("/").toString().trimEnd('/'))
        compose.onNodeWithText("Benutzername").performTextReplacement("admin")
        compose.onNodeWithText("Passwort").performTextReplacement("geheim")
        compose.onNodeWithText("Anmelden").performClick()
        waitFor("login to finish") { !shown("Anmelden") }
        compose.runOnUiThread { (compose.activity.application as KiroApplication).container.onForeground() }
        repeat(20) { Thread.sleep(100); compose.waitForIdle() }
        waitFor("the last chat is resumed") { calls("session.resume").isNotEmpty() && calls("commands.catalog").isNotEmpty() }
    }

    /** The scripted gateway answers on its own threads; the compose clock does not wait for them. */
    private fun settle() = repeat(8) { Thread.sleep(100); compose.waitForIdle() }

    private fun send() = compose.onNodeWithContentDescription("Senden").performClick()

    private fun openHistoryFromMenu() {
        compose.onNodeWithContentDescription("Menü").performClick()
        compose.onNodeWithText("Gespräche").performClick()
    }

    @Test
    fun historyOpensFromAnInboardRightSwipeAndBackReturnsToChat() {
        signInAndConnect()
        compose.onNodeWithContentDescription("Gespräche").assertDoesNotExist()
        val row = compose.onNodeWithText("Einkaufsliste")
        assertFalse("history is closed at startup", row.isDisplayed())
        val requests = calls("session.list").size
        val density = compose.density.density
        fun staysClosed(label: String, gesture: TouchInjectionScope.() -> Unit) {
            compose.onRoot().performTouchInput(gesture)
            assertFalse("history must not open for $label", row.isDisplayed())
        }
        staysClosed("the system edge") {
            swipe(Offset(3 * density, centerY), center, durationMillis = 250)
        }
        staysClosed("a vertical drag") {
            val start = Offset(42 * density, centerY)
            swipe(start, start + Offset(16 * density, -160 * density), durationMillis = 250)
        }
        staysClosed("a drag to the left") {
            val start = Offset(42 * density, centerY)
            swipe(start, start - Offset(36 * density, 0f), durationMillis = 250)
        }
        staysClosed("a short drag") {
            val start = Offset(42 * density, centerY)
            swipe(start, start + Offset(30 * density, 0f), durationMillis = 250)
        }
        staysClosed("a long press followed by a drag") {
            down(Offset(42 * density, centerY))
            advanceEventTime(750)
            moveTo(center)
            up()
        }
        assertEquals(requests, calls("session.list").size)

        field().performTextReplacement("Unsaved chat draft")
        compose.onRoot().performTouchInput {
            swipe(Offset(42 * density, centerY), center, durationMillis = 250)
        }
        waitFor("history opened by swipe") { row.isDisplayed() }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("back closes history") { !row.isDisplayed() }
        assertFalse(compose.activity.isFinishing)
        assertTrue("opening and closing history leaves the draft in the same chat", shown("Unsaved chat draft"))

        openHistoryFromMenu()
        waitFor("the same history opened by the menu") { row.isDisplayed() }
    }

    @Test
    fun theHeaderCanManageTheOnlyServer() {
        signInAndConnect()
        compose.onNodeWithText("Server: ", substring = true).performClick()
        waitFor("server management") { shown("Server hinzufügen") }
    }

    @Test
    fun slashCommandsSuggestRouteAndAnswerInTheChatAndTheRestartAsksFirst() {
        signInAndConnect()

        // 1. a lone "/" lists the offered commands (the three the app answers itself, the catalogue's runnable ones, runnable extras);
        //    `/queue` is registered slash_exec:false, the app runs it itself and offers it (0.7.2). The list scrolls, so /status
        //    (far down) is reached by narrowing in step 2.
        field().performTextInput("/")
        waitFor("suggestions") { shown("/plan") }
        for (n in listOf("/new", "/restart", "/queue", "/title")) assertTrue("$n offered", shown(n))
        assertTrue(shown("Nachricht nach der laufenden Antwort senden", sub = true))
        assertTrue(shown("Befehle neu laden"))

        // 2. typing narrows the list; a tap puts the name into the field
        field().performTextInput("sta")
        waitFor("narrowed") { !shown("/plan") && shown("/status") }
        compose.onNodeWithText("/status").performClick()
        waitFor("list gone after the tap") { !shown("Befehle neu laden") }

        // 3. sending runs slash.exec, answers with a system bubble and sends no prompt
        send()
        waitFor("bubble") { shown("Alles ruhig", sub = true) }
        assertEquals(1, calls("slash.exec").size)
        assertTrue(calls("slash.exec").single().contains("\"command\":\"/status\""))
        assertTrue("no prompt for a command", calls("prompt.submit").isEmpty())
        assertTrue(shown("/status")) // the bubble's title

        // 4. an unknown command is refused with a note, nothing is sent, the line stays in the field
        field().performTextReplacement("/nonsense")
        send()
        waitFor("note") { shown("Unbekannter Befehl: /nonsense") }
        assertEquals(1, calls("slash.exec").size)
        assertTrue(calls("prompt.submit").isEmpty())

        // 5. a path is no command: it goes out as an ordinary message
        field().performTextReplacement("/home/user/notizen.txt")
        send()
        waitFor("path sent as a message") { calls("prompt.submit").isNotEmpty() }
        assertTrue(calls("prompt.submit").single().contains("/home/user/notizen.txt"))
        assertEquals(1, calls("slash.exec").size)

        // 6. /restart: the dialog asks first; "Abbrechen" calls nothing
        field().performTextReplacement("/restart")
        send()
        waitFor("dialog") { shown("Server neu starten?") }
        assertTrue(shown("Laufende Antworten brechen ab.", sub = true))
        compose.onNodeWithText("Abbrechen").performClick()
        waitFor("dialog gone") { !shown("Server neu starten?") }
        assertTrue(synchronized(http) { http.none { it == "POST /api/gateway/restart" } })

        //    confirm: one POST, the banner says "Server startet neu …" (not "Keine Verbindung"), then the app is back and resumes the chat
        field().performTextReplacement("/restart")
        send()
        waitFor("dialog again") { shown("Server neu starten?") }
        val resumesBefore = calls("session.resume").size
        compose.onNodeWithText("Neu starten").performClick()
        waitFor("restart banner") { shown("Server startet neu …") }
        assertFalse("the expected drop is no error banner", shown("Keine Verbindung", sub = true))
        assertEquals(1, synchronized(http) { http.count { it == "POST /api/gateway/restart" } })
        waitFor("reconnected", 30_000) { !shown("Server startet neu …") && calls("session.resume").size > resumesBefore }
        assertFalse(shown("Keine Verbindung", sub = true))

        // 7. /new opens a new chat on this side; nothing about it reaches the server
        field().performTextReplacement("/new")
        send()
        waitFor("fresh chat") { shown("Schreib etwas, um ein neues Gespräch zu beginnen.") }
        assertEquals(1, calls("slash.exec").size)

        assertTrue("config.set must never be used", synchronized(rpc) { rpc.none { "config.set" in it } })
        assertEquals(emptyList<Throwable>(), crashes.toList())
    }

    @Test
    fun theChatListShowsOriginsHidesCronOpensOwnChatsAndReadsTelegramOnly() {
        signInAndConnect()

        // Overflow opens the list; newest first, origin tags, cron hidden, busy chat marked by the data (dot) and listed.
        openHistoryFromMenu()
        waitFor("list") { shown("Einkaufsliste") && shown("Reise") }
        assertTrue(shown("Mein Chat"))
        assertTrue(shown("Telegram"))
        assertFalse("automatic runs are hidden by default", shown("Morgenbrief"))
        assertTrue(shown("Neues Gespräch"))
        compose.onNodeWithText("Automatische Läufe zeigen").performClick()
        waitFor("cron shown") { shown("Morgenbrief") }
        assertTrue(shown("Automatisch"))
        compose.onNodeWithText("Automatische Läufe ausblenden").performClick()
        waitFor("cron hidden again") { !shown("Morgenbrief") }

        // an own chat: resumed (same context), the composer stays
        val resumes = calls("session.resume").size
        compose.onNodeWithText("Reise").performClick()
        settle()
        waitFor("resume of the tapped chat") { calls("session.resume").size > resumes }
        assertTrue(calls("session.resume").last().contains("\"session_id\":\"local-2\""))
        assertFalse(shown("Hier weitermachen"))

        // a Telegram chat: read only. The probe showed that resuming it would mount it on the Telegram lane.
        openHistoryFromMenu()
        waitFor("list again") { shown("Einkaufsliste") }
        val resumesBeforeTelegram = calls("session.resume").size
        compose.onNodeWithText("Einkaufsliste").performClick()
        settle()
        waitFor("read-only bar") { shown("Hier weitermachen") }
        assertTrue(calls("session.transcript").any { "\"session_id\":\"tg-1\"" in it })
        assertEquals("no resume for Telegram", resumesBeforeTelegram, calls("session.resume").size)
        assertTrue(shown("nur zum Lesen", sub = true))

        // "Hier weitermachen": a fresh app chat, the composer starts with the short reference
        compose.onNodeWithText("Hier weitermachen").performClick()
        waitFor("composer back") { !shown("Hier weitermachen") }
        waitFor("reference in the field") { shown("Weiter von Telegram-Chat „Einkaufsliste“:", sub = true) }
        assertTrue(calls("prompt.submit").isEmpty())
        assertEquals(emptyList<Throwable>(), crashes.toList())
    }
}
