package app.kiro

import android.app.Application
import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.PersistentCookieJar
import app.kiro.data.Settings
import app.kiro.push.NtfyEndpoint
import kotlinx.coroutines.cancel
import okhttp3.Cookie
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * The state 0.9.12 left on the owner's phone: signed in, the server stored, the app language set, and none of the 0.10 keys. The
 * push settings of 0.9.12 were defaults that nothing wrote down (push on, port 2586, topics built in): the first start of 0.10
 * must write them down, keep the three agents, and ask for no setup. The server's own agent list is deliberately longer than
 * three, to prove that an upgraded install does not suddenly show more agents.
 */
open class Upgrade0912App(private val stored: Map<String, Any>, private val signedIn: Boolean = true) : KiroApplication() {
    private object PlainBox : app.kiro.data.SecureBox {
        override fun seal(plain: String) = plain
        override fun open(blob: String): String? = blob
    }

    override fun newContainer() = AppContainer(this, box = PlainBox)

    override fun onCreate() {
        val e = getSharedPreferences("kiro_settings", Context.MODE_PRIVATE).edit()
        e.putString("server_url", server.url("/").toString().trimEnd('/'))
        e.putString("username", "Alex")
        e.putString("app_language", "en").putBoolean("app_language_migrated", true)
        e.putBoolean("wake_enabled", false).putString("wake_mode", "always").putString("selected_contact", "willie")
        for ((k, v) in stored) when (v) {
            is Boolean -> e.putBoolean(k, v)
            is Int -> e.putInt(k, v)
            else -> e.putString(k, v.toString())
        }
        e.commit()
        if (signedIn) {
            val jar = PersistentCookieJar(getSharedPreferences("kiro_session", Context.MODE_PRIVATE), PlainBox)
            val exp = System.currentTimeMillis() + 86_400_000
            jar.saveFromResponse(
                server.url("/"),
                listOf(
                    Cookie.Builder().name("hermes_session_at").value("abc").hostOnlyDomain(server.hostName).path("/").expiresAt(exp).build(),
                    Cookie.Builder().name("hermes_session_rt").value("def").hostOnlyDomain(server.hostName).path("/").expiresAt(exp).build(),
                ),
            )
        }
        super.onCreate()
    }

    companion object {
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** A gateway whose `profiles.list` knows far more agents than the three of an upgraded install. */
        val server: MockWebServer by lazy {
            MockWebServer().also { srv ->
                srv.dispatcher = object : Dispatcher() {
                    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path!!.substringBefore('?')) {
                        "/api/auth/me" -> json("""{"user":"admin"}""")
                        "/api/auth/ws-ticket" -> json("""{"ticket":"tk","ttl_seconds":30}""")
                        "/api/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
                            }

                            override fun onMessage(webSocket: WebSocket, text: String) {
                                val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
                                val method = Regex("\"method\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
                                requests += "ws $method"
                                val result = when (method) {
                                    "client.capabilities" -> """{"server_requests":["approval","clarify"]}"""
                                    "session.list" -> """{"sessions":[]}"""
                                    "profiles.list" -> """{"profiles":[{"name":"default","is_default":true},{"name":"willie","has_avatar":true},{"name":"batman"},{"name":"forge"},{"name":"pixel"}]}"""
                                    "profiles.get_asset" -> """{"found":false}"""
                                    else -> "{}"
                                }
                                webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
                            }
                        })
                        else -> json("{}")
                    }
                }
                srv.start()
            }
        }
    }
}

/** 0.9.12 as the owner has it: the push keys were never written, the server's list has five agents. */
class Upgrade0912Plain : Upgrade0912App(emptyMap())

/** 0.9.12 where the owner had switched push off and moved the port: nothing of that may be overwritten. */
class Upgrade0912PushOff : Upgrade0912App(mapOf("push_enabled" to false, "push_port" to 2600))

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w411dp-h891dp-xxhdpi")
class UpgradeFrom0912Test {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun app() = ApplicationProvider.getApplicationContext<Application>() as KiroApplication
    private val serverUrl get() = Upgrade0912App.server.url("/").toString().trimEnd('/')

    @After fun tearDown() {
        runCatching { app().container.scope.cancel() }
        Contacts.install(Contacts.LEGACY)
    }

    @Test @Config(application = Upgrade0912Plain::class)
    fun `an upgraded install is signed in at once with the same server, no setup`() {
        compose.waitForIdle()
        assertEquals(AuthState.SignedIn, app().container.auth.value)
        assertEquals(serverUrl, app().container.settings.serverUrl)
        assertEquals("Alex", app().container.settings.username)
        assertTrue(compose.onAllNodesWithText("Connect Kiro to your Hermes server.").fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithText("Test connection").fetchSemanticsNodes().isEmpty())
        assertEquals("willie", app().container.settings.selectedContact)
    }

    @Test @Config(application = Upgrade0912Plain::class)
    fun `the three agents stay exactly as they were, even though the server lists five`() {
        compose.waitForIdle()
        compose.runOnUiThread { app().container.onForeground() } // Robolectric does not report the process as started (the real app does)
        // The old roster now reads asset metadata too, without opting in to replacing its contacts.
        fun hasAvatarMetadata() = app().container.session.value?.avatars?.snapshot?.value?.available == setOf("willie")
        val end = System.currentTimeMillis() + 20_000
        while (!hasAvatarMetadata() && System.currentTimeMillis() < end) { Thread.sleep(50); compose.waitForIdle() }
        assertTrue("the link was up: ${Upgrade0912App.requests}", Upgrade0912App.requests.contains("ws client.capabilities"))
        assertTrue("avatar metadata reached the legacy roster", hasAvatarMetadata())
        assertEquals(listOf("default", "willie", "batman"), Contacts.all.map { it.profile })
        assertEquals(listOf("Kiro", "Willie", "Batman"), Contacts.all.map { it.name })
        assertEquals(listOf(Color(0xFF1D9BF0), Color(0xFF00BA7C), Color(0xFFFFD400)), Contacts.all.map { it.color })
        assertTrue(Contacts.all.all { it.tagline.isNotBlank() })
        assertTrue(Upgrade0912App.requests.contains("ws profiles.list"))
        assertFalse(app().container.settings.agentsAll)
        assertTrue(app().container.settings.agentsCache.isNullOrBlank())
    }

    @Test @Config(application = Upgrade0912Plain::class)
    fun `push keeps today's values - gateway host, port 2586, topics kiro and kiro-act`() {
        compose.waitForIdle()
        val s = app().container.settings
        assertTrue(s.pushEnabled)
        assertEquals(2586, s.pushPort)
        assertEquals("kiro", s.pushTopic)
        assertEquals("kiro-act", s.pushActionTopic)
        assertEquals("", s.ntfyUrl)
        // The URL the stream opens is byte for byte the one 0.9.12 built.
        val old = NtfyEndpoint.url(serverUrl, 2586, "1796482000")
        val now = NtfyEndpoint.streamUrl(s.serverUrl, s.ntfyUrl, s.pushPort, listOf(s.pushTopic, s.pushActionTopic), "1796482000")
        assertEquals(old, now)
        assertEquals("/kiro,kiro-act/json", now!!.encodedPath)
        assertEquals("the phone actions are on the same topic as before", "kiro-act", s.pushActionTopic)
        assertEquals("Kiro", s.assistantName)
        assertEquals("http://${Upgrade0912App.server.hostName}:8766/latest.json", app.kiro.dist.DistEndpoint.base(s.serverUrl)?.let { app.kiro.dist.DistEndpoint.latest(it).toString() })
    }

    @Test @Config(application = Upgrade0912PushOff::class)
    fun `values the owner changed are not overwritten by the migration`() {
        compose.waitForIdle()
        val s = app().container.settings
        assertFalse(s.pushEnabled)
        assertEquals(2600, s.pushPort)
        assertEquals("kiro", s.pushTopic) // never stored before: written down once
    }

    @Test @Config(application = Upgrade0912Plain::class)
    fun `a second start changes nothing again`() {
        compose.waitForIdle()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("kiro_settings", Context.MODE_PRIVATE)
        val s = app().container.settings
        s.pushEnabled = false
        s.agentsAll = true
        val again = Settings(prefs, hadSession = true)
        assertFalse(again.pushEnabled)
        assertTrue(again.agentsAll)
        assertEquals(serverUrl, again.serverUrl)
        assertNull(prefs.getString("legacy_server", null))
    }
}
