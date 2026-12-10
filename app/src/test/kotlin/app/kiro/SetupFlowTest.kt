package app.kiro

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/** A fresh install of 0.10: nothing stored, English. Written before the application's own start. */
class FreshInstallApp : KiroApplication() {
    override fun onCreate() {
        getSharedPreferences("kiro_settings", Context.MODE_PRIVATE).edit().putString("app_language", "en").putBoolean("app_language_migrated", true).commit()
        super.onCreate()
    }
}

/**
 * 0.10, fresh install: the setup screen (empty address, help text, "Test connection") against a scripted Hermes. Success, wrong
 * password, nothing there, and plain HTTP to a public address - which must be refused before a single request leaves the phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = FreshInstallApp::class, qualifiers = "en-w411dp-h891dp-xxhdpi")
class SetupFlowTest {
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
    @Volatile private var loginCode = 200

    init {
        // The phone has a network (and, like on the owner's phone, a VPN): the link only comes up with a validated network.
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        org.robolectric.Shadows.shadowOf(caps).addTransportType(android.net.NetworkCapabilities.TRANSPORT_VPN)
        org.robolectric.Shadows.shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                requests += "${request.method} $path"
                return when (path) {
                    "/api/auth/providers" -> json("""{"providers":[{"name":"basic","display_name":"Username & Password","supports_password":true}]}""")
                    "/auth/password-login" -> if (loginCode == 200) {
                        json("""{"ok":true}""")
                            .addHeader("Set-Cookie", "hermes_session_at=abc; Path=/; HttpOnly; SameSite=Lax; Max-Age=43200")
                            .addHeader("Set-Cookie", "hermes_session_rt=def; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000")
                    } else json("""{"error":"bad"}""", loginCode)
                    "/api/auth/me" -> json("""{"user":"admin"}""")
                    "/api/auth/ws-ticket" -> json("""{"ticket":"tk","ttl_seconds":30}""")
                    "/auth/logout" -> json("{}")
                    "/api/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
                            val result = when {
                                "client.capabilities" in text -> """{"server_requests":["approval","clarify"]}"""
                                "session.list" in text -> """{"sessions":[]}"""
                                // The agents of the server: a known one and one the app has never heard of.
                                "profiles.list" in text -> """{"profiles":[{"name":"default","is_default":true,"display_name":"","description":""},
                                    {"name":"gardener","is_default":false,"display_name":"Gardener","description":"Plants and weather"}]}"""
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

    @After fun tearDown() {
        server.shutdown()
        runCatching { app().container.scope.cancel() }
        Contacts.install(Contacts.LEGACY) // the agent list is process-wide: leave it as the other tests expect it
    }

    private fun app() = ApplicationProvider.getApplicationContext<Application>() as KiroApplication
    private fun address() = server.url("/").toString().trimEnd('/')

    private fun fill(addr: String, user: String = "admin", pw: String = "secret") {
        compose.onNodeWithText("Server").performTextReplacement(addr)
        compose.onNodeWithText("Username").performTextReplacement(user)
        compose.onNodeWithText("Password").performTextReplacement(pw)
    }

    /** Waits for [cond] while the main looper keeps running (the link's answers are posted to it). */
    private fun awaitIdle(ms: Long = 20_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timed out; requests=$requests state=${app().container.session.value?.client?.state?.value}" }
            Thread.sleep(50)
            compose.waitForIdle()
        }
    }

    private fun waitForText(text: String, ms: Long = 15_000) = compose.waitUntil(ms) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun aFreshInstallShowsTheSetupScreenWithAnEmptyAddress() {
        compose.waitForIdle()
        compose.onNodeWithText("Connect Kiro to your Hermes server.").assertExists()
        compose.onNodeWithText("Test connection").assertExists()
        compose.onNodeWithText("never expose Hermes to the public internet", substring = true, ignoreCase = true).assertExists()
        assertEquals("", app().container.settings.serverUrl)
        assertFalse("push starts off", app().container.settings.pushEnabled)
        assertEquals(1, Contacts.all.size) // nothing known yet: just the default agent
    }

    @Test
    fun testConnectionWithAGoodLoginSaysConnectedAndChangesNothingYet() {
        compose.waitForIdle()
        fill(address())
        compose.onNodeWithText("Test connection").performClick()
        waitForText("Connected. This is a Hermes server")
        assertEquals("the test never stores the server", "", app().container.settings.serverUrl)
        compose.onNodeWithText("Connect Kiro to your Hermes server.").assertExists() // still the setup screen
        assertTrue(requests.toString(), "POST /auth/logout" in requests) // the test session was ended again
    }

    @Test
    fun testConnectionWithAWrongPasswordSaysSo() {
        loginCode = 401
        compose.waitForIdle()
        fill(address())
        compose.onNodeWithText("Test connection").performClick()
        waitForText("Wrong username or password", 15_000)
        assertFalse("no ticket after a refused login", requests.any { it.contains("ws-ticket") })
    }

    @Test
    fun testConnectionToNothingSaysUnreachable() {
        val dead = MockWebServer().also { it.start() }
        val addr = dead.url("/").toString().trimEnd('/')
        dead.shutdown()
        compose.waitForIdle()
        fill(addr)
        compose.onNodeWithText("Test connection").performClick()
        waitForText("Nothing answered at this address")
    }

    @Test
    fun plainHttpToAPublicAddressIsRefusedBeforeAnyRequestLeaves() {
        compose.waitForIdle()
        fill("http://203.0.113.7:9120")
        compose.onNodeWithText("Test connection").performClick()
        waitForText("Plain HTTP is only allowed to private addresses")
        // And signing in is refused the same way (nothing is stored, nothing is sent).
        compose.onNodeWithText("Sign in").performClick()
        waitForText("Plain HTTP is only allowed to private addresses")
        assertEquals("", app().container.settings.serverUrl)
        assertTrue("nothing reached the scripted server", requests.isEmpty())
    }

    @Test
    fun anAddressWithoutASchemeAndAPublicNameBecomesHttps() {
        assertEquals("https://example.org", app().container.settings.let { app.kiro.data.Settings.normalizeServerUrl("example.org") })
        assertEquals("http://100.64.0.1:9120", app.kiro.data.Settings.normalizeServerUrl("100.64.0.1:9120"))
        assertEquals("http://192.168.1.5:9120", app.kiro.data.Settings.normalizeServerUrl("192.168.1.5:9120"))
        assertEquals("https://my-server.tail1234.ts.net", app.kiro.data.Settings.normalizeServerUrl("my-server.tail1234.ts.net"))
        assertEquals("https://example.org:8443", app.kiro.data.Settings.normalizeServerUrl("https://example.org:8443/"))
    }

    @Test
    fun signingInStoresTheServerAndTheAgentsComeFromTheServer() {
        compose.waitForIdle()
        fill(address())
        compose.onNodeWithText("Sign in").performClick()
        // (While it signs in the button shows a spinner, so "Sign in" is gone early: wait for the stored address.)
        compose.waitUntil(15_000) { crashes.isNotEmpty() || app().container.settings.serverUrl.isNotEmpty() }
        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
        assertEquals(address(), app().container.settings.serverUrl)
        awaitIdle { app().container.session.value != null }
        compose.runOnUiThread { app().container.onForeground() } // Robolectric does not report the process as started (the real app does)
        // profiles.list answers once the link is up: the agent the app does not know by name shows up, named by the server.
        awaitIdle { Contacts.all.any { it.profile == "gardener" } }
        val g = Contacts.byProfile("gardener")
        assertEquals("Gardener", g.name)
        assertEquals("G", g.initial)
        assertEquals("Plants and weather", g.tagline)
        assertEquals(listOf("default", "gardener"), Contacts.all.map { it.profile })
        assertFalse("push stays off on a fresh install", app().container.settings.pushEnabled)
        assertTrue(requests.any { it.contains("/api/ws") })
    }
}
