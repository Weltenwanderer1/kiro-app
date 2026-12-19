package app.kiro

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToString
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
 * 0.13.1: the top bar's "Hermes update available" icon against a scripted gateway (shapes as in [HermesUpdateFlowTest]). The icon
 * follows the server's non-forced update check, starts the very `/update` flow (question first, nothing POSTed before it), and goes
 * away once the check after the run says Hermes is current. The POST exists only here, against the mock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class HermesUpdateIconFlowTest {
    private val server = MockWebServer()
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
    private val rpc = Collections.synchronizedList(mutableListOf<String>())
    private val http = Collections.synchronizedList(mutableListOf<String>())
    private val sockets = Collections.synchronizedList(mutableListOf<WebSocket>())

    /** After `/restart` the gateway refuses new sockets for a moment, like a process that is starting up. */
    @Volatile private var downUntil = 0L
    @Volatile private var updateStarted = false
    @Volatile private var statusAfterStart = 0

    /** What `GET api/hermes/update/check` answers: "available", "current", or an HTTP code. */
    @Volatile private var checkAnswer = "available"
    private val checkQueries = Collections.synchronizedList(mutableListOf<String?>())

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
                    "/api/hermes/update/check" -> {
                        checkQueries += request.requestUrl?.query
                        when (checkAnswer) {
                            "available" -> json("""{"install_method":"git","current_version":"1.0.0+394.gde69cdd.dirty","behind":-1,"update_available":true,"can_apply":true,"update_command":"hermes update","message":null,"commits":[]}""")
                            "current" -> json("""{"install_method":"git","current_version":"1.0.1","behind":0,"update_available":false,"can_apply":true,"update_command":"hermes update","message":"You're on the latest version.","commits":[]}""")
                            else -> json("""{"detail":"Not Found"}""").setResponseCode(checkAnswer.toInt())
                        }
                    }
                    "/api/hermes/update/active-work" -> json("""{"active_work":[{"kind":"managed","title":"Aufgabe eins","profile":"forge","session_id":"x-1"},{"kind":"cron","title":null,"profile":"willie","session_id":null}],"count":2}""")
                    "/api/actions/hermes-update/status" -> {
                        val idle = json("""{"name":"hermes-update","running":false,"exit_code":null,"pid":null,"lines":[]}""")
                        if (!updateStarted) idle else when (statusAfterStart++) {
                            0 -> json("""{"name":"hermes-update","running":true,"exit_code":null,"pid":42,"lines":[]}""")
                            1, 2, 3 -> MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START) // the gateway restarts
                            else -> idle
                        }
                    }
                    "/api/hermes/update" -> {
                        updateStarted = true
                        checkAnswer = "current" // after this run Hermes is current
                        json("""{"ok":true,"pid":42,"name":"hermes-update","action_id":"0123456789abcdef0123456789abcdef"}""")
                    }
                    "/api/hermes/update/receipt" -> json("""{"receipt":{"outcome":"success","started_at":"${java.time.Instant.now().plusSeconds(1)}","finished_at":"${java.time.Instant.now().plusSeconds(30)}","action_id":"0123456789abcdef0123456789abcdef","pre_update":{"version":"0.23.6"},"post_update":{"version":"1.0.0"}},"summary":{}}""")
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

    private val ICON = "Hermes-Update verfügbar"
    private fun iconShown() = compose.onAllNodesWithContentDescription(ICON).fetchSemanticsNodes().isNotEmpty()
    private fun checks() = synchronized(http) { http.count { it == "GET /api/hermes/update/check" } }

    @Test
    fun theIconStartsTheUpdateFlowAndGoesAwayAfterTheRun() {
        signInAndConnect()
        waitFor("the update icon") { iconShown() }
        assertTrue("only the non-forced check", synchronized(checkQueries) { checkQueries.all { it == null || "force" !in it } })
        assertEquals("asked once although it connected and came to the foreground", 1, checks())

        // 1. a tap asks first, like /update; "Abbrechen" starts nothing and the icon is back
        compose.onNodeWithContentDescription(ICON).performClick()
        waitFor("dialog") { shown("Hermes aktualisieren?") }
        assertTrue(shown("Gerade aktiv: 2"))
        assertFalse("no second start while the question is open", iconShown())
        compose.onNodeWithText("Abbrechen").performClick()
        waitFor("dialog gone") { !shown("Hermes aktualisieren?") && iconShown() }
        assertTrue(synchronized(http) { http.none { it == "POST /api/hermes/update" } })

        // 2. again and "Aktualisieren": one POST, the run is followed, then the check after it says current: no icon
        compose.onNodeWithContentDescription(ICON).performClick()
        waitFor("dialog again") { shown("Hermes aktualisieren?") }
        compose.onNodeWithText("Aktualisieren").performClick()
        waitFor("result line", 40_000) { shown("Hermes aktualisiert: v0.23.6 → v1.0.0.") }
        waitFor("the check after the run") { checks() >= 2 && !iconShown() }
        assertEquals(1, synchronized(http) { http.count { it == "POST /api/hermes/update" } })
        assertTrue("nothing went to the model", calls("prompt.submit").isEmpty() && calls("slash.exec").isEmpty())
        assertEquals(emptyList<Throwable>(), crashes.toList())
    }

    @Test
    fun aServerWithoutTheRouteNeverShowsTheIconAndSaysNothing() {
        checkAnswer = "404"
        signInAndConnect()
        waitFor("the check") { checks() >= 1 }
        settle()
        assertFalse(iconShown())
        assertFalse("silent: no line in the chat", shown("/update", sub = true))
        // Remembered for this server: coming back to the foreground does not ask again.
        compose.runOnUiThread { (compose.activity.application as KiroApplication).container.onForeground() }
        settle()
        assertEquals(1, checks())
        assertFalse(iconShown())
        assertEquals(emptyList<Throwable>(), crashes.toList())
    }
}
