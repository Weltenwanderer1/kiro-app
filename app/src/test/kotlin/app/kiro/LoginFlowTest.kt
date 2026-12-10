package app.kiro

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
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

/** The real activity, the real container, a scripted gateway: type credentials, press Anmelden, nothing may crash. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LoginFlowTest {
    @org.junit.After fun contactsOf0912() = Contacts.install(Contacts.LEGACY) // a fresh sign-in leaves the one default agent behind

    private val server = MockWebServer()
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())

    init {
        // Before the activity (and the Application's container) exists: the phone is on Tailscale.
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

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
                    "/api/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
                            val result = when {
                                "client.capabilities" in text -> """{"server_requests":["approval","clarify"]}"""
                                "session.list" in text -> """{"sessions":[]}"""
                                else -> "{}"
                            }
                            webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
                        }
                    })
                    else -> json("{}")
                }
            }
        }
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun loginWithValidCredentialsOpensTheChatWithoutCrashing() {
        compose.onNodeWithText("Anmelden").assertExists()
        compose.onNodeWithText("Server").performTextReplacement(server.url("/").toString().trimEnd('/'))
        compose.onNodeWithText("Benutzername").performTextReplacement("admin")
        compose.onNodeWithText("Passwort").performTextReplacement("geheim")
        // The 0.10 setup text makes the screen taller than this small test window: scroll to the button first.
        compose.onNodeWithText("Anmelden").performScrollTo().performClick()

        compose.waitUntil(15_000) {
            crashes.isNotEmpty() || compose.onAllNodesWithText("Anmelden").fetchSemanticsNodes().isEmpty()
        }
        // Let the socket handshake and the first screen settle.
        repeat(20) { Thread.sleep(100); compose.waitForIdle() }

        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
        assertTrue("still on the login screen", compose.onAllNodesWithText("Anmelden").fetchSemanticsNodes().isEmpty())
    }
}
