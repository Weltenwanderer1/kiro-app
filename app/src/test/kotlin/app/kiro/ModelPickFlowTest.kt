package app.kiro

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performTextReplacement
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
 * Model choice per chat, end to end: the real activity against a scripted gateway. The chip shows the model out of the
 * session's `info`, the sheet offers only Claude-Abo and Mistral-API, a pick sends a fenced `session.mutate`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi") // phone-sized: a lazy list only composes the rows that fit
class ModelPickFlowTest {
    private val server = MockWebServer()
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
    private val rpc = Collections.synchronizedList(mutableListOf<String>())

    init {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
        // Kiro reopens the chat it had open last: an existing session, so the chip comes from its `info`.
        Settings(ctx).as0912Owner().apply {
            setLastSession("default", "local-1")
            lockEnabled = false // delivering the foreground callback below would otherwise raise the fingerprint lock
        }
        // 0.13: an owner from before the update. The first start of 0.13 marked the server; with Claude signed in it keeps exactly
        // the old allow-list, so the other signed-in providers stay out of the chat.
        ctx.getSharedPreferences("kiro_settings", Context.MODE_PRIVATE).edit()
            .putString(app.kiro.protocol.ChatOffer.KEY, app.kiro.protocol.ChatOffer(app.kiro.protocol.ChatOffer.Base.PENDING).encode()).commit()
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val claude = "claude-subscription-directsdk-experimental"

    private val catalogJson = """{"provider":"$claude","model":"claude-sonnet-5-5[1m]","providers":[
        {"slug":"openrouter","name":"OpenRouter","authenticated":true,"models":["x/y-1","x/y-2"]},
        {"slug":"$claude","name":"Claude Subscription DirectSDK (Experimental)","authenticated":true,"is_current":true,
         "models":["claude-sonnet-5-5[1m]","claude-opus-5-5[1m]","claude-haiku-5-5[1m]","claude-fable-5"]},
        {"slug":"opencode-go","name":"OpenCode Go","authenticated":true,"models":["glm-5"]},
        {"slug":"mistral","name":"mistral","authenticated":true,"aliases":["custom:mistral","mistral"],
         "models":["deepseek-v4-1-flash-1017","mistral-large-4","mistral-small-latest"]}]}"""

    private val resumeJson = """{"session_id":"local-1","stored_session_id":"local-1","messages":[],"message_count":0,"running":false,
        "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub1","revision":1,"execution_generation":1,
        "pending":[],"prompts":[],"info":{"provider":"$claude","model":"claude-sonnet-5-5[1m]","reasoning_effort":"high"}}"""

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                return when (path) {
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
                "session.resume" -> resumeJson
                "session.transcript" -> """{"rows":[]}"""
                "session.mutate" -> {
                    val op = Regex("\"operation\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                    val rev = Regex("\"expected_revision\":(\\d+)").find(text)!!.groupValues[1].toLong() + 1
                    val gen = Regex("\"expected_generation\":(\\d+)").find(text)!!.groupValues[1].toLong() + 1
                    val tail = if (op == "model") {
                        val m = Regex("\"model\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                        val p = Regex("\"provider\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                        ""","model":"$m","provider":"$p""""
                    } else {
                        val e = Regex("\"effort\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                        ""","effort":"$e""""
                    }
                    """{"session_id":"local-1","revision":$rev,"execution_generation":$gen,"operation":"$op"$tail}"""
                }
                else -> "{}"
            }
            webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
        try {
            compose.waitUntil(timeoutMs) { crashes.isNotEmpty() || cond() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(
                "timeout waiting for $what; login still shown=${shown("Anmelden")}, http requests=${server.requestCount}, " +
                    "rpc so far: ${rpc.map { it.take(90) }}\nUI: ${runCatching { compose.onRoot().printToString(1800) }.getOrElse { it.toString() }}",
                e,
            )
        }
        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
    }

    private fun mutates() = synchronized(rpc) { rpc.filter { "\"method\":\"session.mutate\"" in it } }

    @Test
    fun chipShowsTheSessionsModelTheSheetOffersOnlyAllowedProvidersAndAPickSendsMutate() {
        compose.onNodeWithText("Server").performTextReplacement(server.url("/").toString().trimEnd('/'))
        compose.onNodeWithText("Benutzername").performTextReplacement("admin")
        compose.onNodeWithText("Passwort").performTextReplacement("geheim")
        compose.onNodeWithText("Anmelden").performClick()

        waitFor("login to finish") { !shown("Anmelden") }
        // Robolectric never delivers ProcessLifecycleOwner's ON_START, so the app would believe it is in the background
        // and not open the socket; deliver the callback by hand.
        compose.runOnUiThread { (compose.activity.application as KiroApplication).container.onForeground() }
        // Let the socket handshake settle (real threads; the compose clock does not wait for them).
        repeat(20) { Thread.sleep(100); compose.waitForIdle() }

        // 1. chip: model + depth out of the session's info
        waitFor("chip from info") { shown("Sonnet 5.5 · hoch") }

        // 2. sheet: Claude-Abo and Mistral-API only, with the friendly names; the default is offered on top
        compose.onNodeWithText("Sonnet 5.5 · hoch").performClick()
        waitFor("sheet") { shown("Mistral-API") }
        assertTrue(shown("Claude-Abo"))
        assertTrue(shown("Claude Opus 5.5"))
        assertTrue(shown("DeepSeek V4.1 Flash"))
        assertTrue(shown("Mistral Large 4"))
        assertTrue(shown("Standard für Kiro"))
        assertTrue(shown("Weitere (1)")) // claude-fable-5 hides behind "Weitere"
        for (hidden in listOf("OpenRouter", "OpenCode Go", "x/y-1", "glm-5")) assertTrue("$hidden must stay hidden", !shown(hidden))

        // 3. pick: one fenced session.mutate with the fences of the resumed session, never config.set
        compose.onNodeWithText("DeepSeek V4.1 Flash").performClick()
        waitFor("mutate sent") { mutates().isNotEmpty() }
        val m = mutates().single()
        assertTrue(m, "\"operation\":\"model\"" in m)
        assertTrue(m, "\"model\":\"deepseek-v4-1-flash-1017\"" in m && "\"provider\":\"mistral\"" in m)
        assertTrue(m, "\"expected_revision\":1" in m && "\"expected_generation\":1" in m)
        assertTrue(m, "\"request_id\":\"" in m)
        waitFor("chip follows the confirmation") { shown("DeepSeek V4.1 Flash · hoch") }

        // 4. depth: the next mutate carries the fresh fences from the first answer
        compose.onNodeWithText("Niedrig").performClick()
        waitFor("reasoning mutate") { mutates().size == 2 }
        val e = mutates()[1]
        assertTrue(e, "\"operation\":\"reasoning\"" in e && "\"effort\":\"low\"" in e)
        assertTrue(e, "\"expected_revision\":2" in e && "\"expected_generation\":2" in e)
        waitFor("chip depth") { shown("DeepSeek V4.1 Flash · niedrig") }

        assertTrue("config.set must never be used", synchronized(rpc) { rpc.none { "config.set" in it } })
        assertEquals(emptyList<Throwable>(), crashes.toList())
    }
}
