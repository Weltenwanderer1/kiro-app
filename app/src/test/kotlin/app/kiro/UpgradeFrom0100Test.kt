package app.kiro

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.PersistentCookieJar
import app.kiro.data.Settings
import app.kiro.protocol.ScheduledMessage
import app.kiro.protocol.ScheduledState
import app.kiro.protocol.ServerProfile
import app.kiro.protocol.ServerProfiles
import app.kiro.push.FileInboxStorage
import app.kiro.push.InboxItem
import app.kiro.schedule.EncryptedScheduledStorage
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

/**
 * The state 0.10.0 left on a phone: ONE server, signed in, schema 1, push on with its topics, three agents cached, a scheduled message
 * waiting, a message in the inbox - and none of the 0.11 keys. The first start of 0.11 must make that server number 1 without moving a
 * file, without a new login and without a setup screen. (The upgrade from 0.9.12 is [UpgradeFrom0912Test]; it stays green.)
 */
open class Upgrade0100App : KiroApplication() {
    private object PlainBox : app.kiro.data.SecureBox {
        override fun seal(plain: String) = plain
        override fun open(blob: String): String? = blob
    }

    override fun newContainer() = AppContainer(this, box = PlainBox)

    override fun onCreate() {
        val e = getSharedPreferences("kiro_settings", Context.MODE_PRIVATE).edit()
        e.putString("server_url", server.url("/").toString().trimEnd('/'))
        e.putString("username", "alex")
        e.putString("app_language", "en").putBoolean("app_language_migrated", true)
        e.putInt("settings_schema", 1) // what 0.10.0 wrote
        e.putBoolean("push_enabled", true).putInt("push_port", 2586).putString("push_topic", "kiro").putString("push_action_topic", "kiro-act")
        e.putBoolean("agents_all", true).putString("selected_contact", "willie").putBoolean("lock_enabled", false)
        e.putString("agents_cache", ServerProfiles.encode(listOf(ServerProfile("default", isDefault = true), ServerProfile("willie"), ServerProfile("forge"))))
        e.putString("last_session_willie", "local-42")
        e.commit()
        val jar = PersistentCookieJar(getSharedPreferences("kiro_session", Context.MODE_PRIVATE), PlainBox)
        val exp = System.currentTimeMillis() + 86_400_000
        jar.saveFromResponse(
            server.url("/"),
            listOf(
                Cookie.Builder().name("hermes_session_at").value("abc").hostOnlyDomain(server.hostName).path("/").expiresAt(exp).build(),
                Cookie.Builder().name("hermes_session_rt").value("def").hostOnlyDomain(server.hostName).path("/").expiresAt(exp).build(),
            ),
        )
        EncryptedScheduledStorage(File(filesDir, "scheduled.bin"), PlainBox).save(
            ScheduledState(items = listOf(ScheduledMessage("s-1", "willie", "local-42", "Plan vom Vortag", emptyList(), System.currentTimeMillis() + 3_600_000, System.currentTimeMillis()))),
        )
        FileInboxStorage(File(filesDir, "inbox.json")).save(listOf(InboxItem("i-1", System.currentTimeMillis() / 1000, "Bericht", "Alles gut", 3)))
        super.onCreate()
    }

    companion object {
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val cookies: MutableList<String> = Collections.synchronizedList(mutableListOf())

        val server: MockWebServer by lazy {
            MockWebServer().also { srv ->
                srv.dispatcher = object : Dispatcher() {
                    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        request.getHeader("Cookie")?.let { cookies += it }
                        return when (request.path!!.substringBefore('?')) {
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
                                        "profiles.list" -> """{"profiles":[{"name":"default","is_default":true},{"name":"willie"},{"name":"forge"}]}"""
                                        else -> "{}"
                                    }
                                    webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
                                }
                            })
                            else -> json("{}")
                        }
                    }
                }
                srv.start()
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w411dp-h891dp-xxhdpi", application = Upgrade0100App::class)
class UpgradeFrom0100Test {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun app() = ApplicationProvider.getApplicationContext<Application>() as KiroApplication
    private val serverUrl get() = Upgrade0100App.server.url("/").toString().trimEnd('/')

    @After fun tearDown() {
        runCatching { app().container.scope.cancel() }
        Contacts.install(Contacts.LEGACY)
    }

    @Test fun `a 0_10 install starts on 0_11 signed in with the same server, no setup and no new login`() {
        compose.waitForIdle()
        val c = app().container
        assertEquals(AuthState.SignedIn, c.auth.value)
        assertEquals(serverUrl, c.settings.serverUrl)
        assertEquals("alex", c.settings.username)
        assertTrue(compose.onAllNodesWithText("Connect Kiro to your Hermes server.").fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithText("Test connection").fetchSemanticsNodes().isEmpty())
        assertTrue("the saved cookies were used: ${Upgrade0100App.cookies}", Upgrade0100App.cookies.let { it.isEmpty() || it.all { c -> "abc" in c } })
    }

    @Test fun `the server becomes number 1 - active, host name as label, actions as they were, own update source on`() {
        compose.waitForIdle()
        val s = app().container.settings
        assertEquals(listOf("1"), s.serverIds())
        assertEquals("1", s.activeId)
        assertEquals(Upgrade0100App.server.hostName, s.server("1").label)
        assertTrue("0.10 had phone actions on", s.server("1").actionsEnabled)
        assertEquals("1", s.updatesServerId)
        assertEquals(1, app().container.servers.value.size)
        assertEquals("http://${Upgrade0100App.server.hostName}:8766/latest.json", app.kiro.dist.DistEndpoint.base(s.updatesServerUrl)?.let { app.kiro.dist.DistEndpoint.latest(it).toString() })
    }

    @Test fun `the same agents and the same selected agent, push on with its topics`() {
        compose.waitForIdle()
        val c = app().container
        assertEquals(listOf("default", "willie", "forge"), Contacts.all.map { it.profile })
        assertEquals("willie", c.settings.selectedContact)
        assertEquals("local-42", c.settings.lastSession("willie"))
        assertTrue(c.settings.pushEnabled)
        assertEquals("kiro", c.settings.pushTopic)
        assertEquals("kiro-act", c.settings.pushActionTopic)
        assertTrue("the stream of the one server would run", c.pushWanted)
    }

    @Test fun `scheduled messages and the inbox are kept in their old files, now belonging to server 1`() {
        compose.waitForIdle()
        val c = app().container
        val end = System.currentTimeMillis() + 10_000
        while ((c.scheduled.items.value.isEmpty() || c.inbox.items.value.isEmpty()) && System.currentTimeMillis() < end) { Thread.sleep(50); compose.waitForIdle() }
        assertEquals(listOf("s-1"), c.scheduled.items.value.map { it.id })
        assertEquals("Plan vom Vortag", c.scheduled.items.value.single().text)
        assertEquals(listOf("i-1"), c.inbox.items.value.map { it.id })
        assertEquals("1", c.inbox.items.value.single().server)
        val dir = app().filesDir
        assertTrue("same file as 0.10", File(dir, "scheduled.bin").exists() && File(dir, "inbox.json").exists())
        assertFalse("nothing copied or moved", File(dir, "scheduled-1.bin").exists() || File(dir, "inbox-1.json").exists())
        assertTrue(c.dataOf("1").cookieJar.hasSession())
    }

    @Test fun `a second start changes nothing again and leaves the stored choices alone`() {
        compose.waitForIdle()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("kiro_settings", Context.MODE_PRIVATE)
        val s = app().container.settings
        s.pushEnabled = false
        s.server("1").actionsEnabled = false
        s.setUpdatesFrom("1", false)
        val again = Settings(prefs, hadSession = true)
        assertFalse(again.pushEnabled)
        assertFalse(again.server("1").actionsEnabled)
        assertEquals(null, again.updatesServerId)
        assertEquals(listOf("1"), again.serverIds())
        assertEquals(serverUrl, again.serverUrl)
    }
}
