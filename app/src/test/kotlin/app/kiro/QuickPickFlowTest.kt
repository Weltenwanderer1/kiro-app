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
 * 0.13 quick picker, end to end: the real activity against a scripted gateway. An empty new chat shows the agent's default as the
 * recent entry and the server's recommendation (a frontier answer is skipped); a pick is a per-session pick (no `api/model/set`, no
 * `config.set`), sent as `session.mutate` before the first prompt; the picker is gone after the first send; the turn that ran is
 * recorded as a recent model.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class QuickPickFlowTest {
    private val server = MockWebServer()
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
    private val rpc = Collections.synchronizedList(mutableListOf<String>())
    private val http = Collections.synchronizedList(mutableListOf<String>())

    init {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
        Settings(ctx).as0912Owner().apply { lockEnabled = false } // no last session: the app opens an empty new chat
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val claude = "claude-subscription-directsdk-experimental"

    private val catalogJson = """{"provider":"$claude","model":"claude-sonnet-5-5[1m]","providers":[
        {"slug":"$claude","name":"Claude Subscription","authenticated":true,"models":["claude-sonnet-5-5[1m]","claude-opus-5-5[1m]","claude-haiku-5-5[1m]"]},
        {"slug":"mistral","name":"mistral","authenticated":true,"aliases":["custom:mistral","mistral"],"models":["deepseek-v4-1-flash-1017","mistral-large-4"]}]}"""

    private val sessionJson = """{"session_id":"local-2","stored_session_id":"local-2","messages":[],"message_count":0,"running":false,
        "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub-2","revision":1,"execution_generation":1,
        "pending":[],"prompts":[],"info":{"provider":"$claude","model":"claude-sonnet-5-5[1m]","reasoning_effort":"high"}}"""

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                http += "${request.method} ${request.path}"
                return when (path) {
                    "/api/auth/providers" -> json("""{"providers":[{"name":"basic","display_name":"Username & Password","supports_password":true}]}""")
                    "/auth/password-login" -> json("""{"ok":true}""")
                        .addHeader("Set-Cookie", "hermes_session_at=abc; Path=/; HttpOnly; SameSite=Lax; Max-Age=43200")
                        .addHeader("Set-Cookie", "hermes_session_rt=def; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000")
                    "/api/auth/me" -> json("""{"user":"admin"}""")
                    "/api/auth/ws-ticket" -> json("""{"ticket":"tk","ttl_seconds":30}""")
                    "/api/ws" -> MockResponse().withWebSocketUpgrade(gateway())
                    // Claude's curation answers a frontier tier (the app skips it), Mistral's a cost-safe model.
                    "/api/model/recommended-default" ->
                        if (request.requestUrl!!.queryParameter("provider") == claude) json("""{"provider":"$claude","model":"claude-opus-5-5[1m]","free_tier":null}""")
                        else json("""{"provider":"mistral","model":"mistral-large-4","free_tier":null}""")
                    else -> json("{}")
                }
            }
        }
        server.start()
    }

    private fun gateway() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
            val method = Regex("\"method\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            rpc += text
            val result = when (method) {
                "client.capabilities" -> """{"server_requests":["approval","clarify"]}"""
                "session.list" -> """{"sessions":[]}"""
                "model.options" -> catalogJson
                "session.create" -> sessionJson
                "session.transcript" -> """{"rows":[]}"""
                "prompt.submit" -> """{"admission_id":"a1","status":"streaming","sequence":1}"""
                "session.mutate" -> {
                    val m = Regex("\"model\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                    val p = Regex("\"provider\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                    """{"session_id":"local-2","revision":2,"execution_generation":2,"operation":"model","model":"$m","provider":"$p"}"""
                }
                else -> "{}"
            }
            webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
            if (method == "prompt.submit") {
                // The turn runs and ends: from here the model counts as used.
                webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"local-2","seq":1,"replay_epoch":"e1","execution_generation":2,"payload":{"text":"Hallo zurück"}}}""")
            }
        }
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun described(desc: String) = compose.onAllNodesWithContentDescription(desc).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        try {
            // The main looper is paused under Robolectric and waitUntil does not run it: a condition that only reads the scripted
            // gateway (not the UI) would never let a reply that resumes on Dispatchers.Main through. Run what is due on each check.
            compose.waitUntil(timeoutMs) { shadowOf(android.os.Looper.getMainLooper()).idle(); crashes.isNotEmpty() || cond() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(
                "timeout waiting for $what; http=${http.toList()}, rpc so far: ${rpc.map { it.take(90) }}\nUI: ${runCatching { compose.onRoot().printToString(1800) }.getOrElse { it.toString() }}",
                e,
            )
        }
        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
    }

    private fun calls(m: String) = synchronized(rpc) { rpc.filter { "\"method\":\"$m\"" in it } }

    @Test
    fun anEmptyNewChatOffersRecentAndRecommendedAPickIsPerSessionAndThePickerGoesWithTheFirstMessage() {
        compose.onNodeWithText("Server").performTextReplacement(server.url("/").toString().trimEnd('/'))
        compose.onNodeWithText("Benutzername").performTextReplacement("admin")
        compose.onNodeWithText("Passwort").performTextReplacement("geheim")
        compose.onNodeWithText("Anmelden").performClick()
        waitFor("login to finish") { !shown("Anmelden") }
        compose.runOnUiThread { (compose.activity.application as KiroApplication).container.onForeground() }
        repeat(20) { Thread.sleep(100); compose.waitForIdle() }

        // 1. the picker: the default as "recent" (fresh install), Mistral's recommendation (Claude answered Opus: skipped)
        waitFor("picker") { shown("Modell für dieses Gespräch") }
        waitFor("recommendation") { described("Mistral Large 4, Mistral-API, Empfohlen") }
        assertTrue(described("Claude Sonnet 5.5, Claude-Abo, Zuletzt"))
        assertTrue(shown("Weitere Modelle …"))
        val asked = synchronized(http) { http.filter { "/api/model/recommended-default" in it } }
        assertEquals(listOf("GET /api/model/recommended-default?provider=$claude&profile=default", "GET /api/model/recommended-default?provider=mistral&profile=default"), asked)

        // 2. a pick waits for the first message (no session yet), the chip marks it as not confirmed
        compose.onNodeWithContentDescription("Mistral Large 4, Mistral-API, Empfohlen").performClick()
        waitFor("chip shows the pending pick") { shown("Mistral Large 4 …") }
        assertTrue(calls("session.mutate").isEmpty())
        assertTrue("typing does not hide the picker", run { compose.onNode(hasSetTextAction()).performTextInput("Hallo"); compose.waitForIdle(); shown("Modell für dieses Gespräch") })

        // 3. the first message: model pick first, then the prompt; the picker is gone and stays gone
        compose.onNodeWithContentDescription("Senden").performClick()
        waitFor("prompt sent") { calls("prompt.submit").isNotEmpty() }
        val mutate = calls("session.mutate").single()
        assertTrue(mutate, "\"operation\":\"model\"" in mutate && "\"model\":\"mistral-large-4\"" in mutate && "\"provider\":\"mistral\"" in mutate)
        assertTrue(rpc.indexOf(mutate) < rpc.indexOf(calls("prompt.submit").single()))
        waitFor("picker gone") { !shown("Modell für dieses Gespräch") }
        waitFor("chip confirmed") { shown("Mistral Large 4 · hoch") }

        // 4. the turn ran with it: it is the first recent model of this server and agent (server 1: the plain key)
        val prefs = compose.activity.getSharedPreferences("kiro_settings", Context.MODE_PRIVATE)
        waitFor("recent recorded") { prefs.getString("quick_recent_default", null)?.contains("mistral-large-4") == true }
        assertTrue(prefs.getString("quick_recent_default", null)!!.startsWith("""[{"p":"mistral","m":"mistral-large-4"}"""))
        repeat(5) { Thread.sleep(100); compose.waitForIdle() }
        assertTrue(!shown("Modell für dieses Gespräch"))

        // Never the agent's default model: no api/model/set, no config.set, no write route at all.
        assertTrue(synchronized(http) { http.none { "/api/model/set" in it || it.startsWith("PUT ") || it.startsWith("DELETE ") } })
        assertTrue(synchronized(rpc) { rpc.none { "config.set" in it } })
        assertEquals(emptyList<Throwable>(), crashes.toList())
    }
}
