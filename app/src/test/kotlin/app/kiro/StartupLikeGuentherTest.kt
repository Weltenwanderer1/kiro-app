package app.kiro

import android.Manifest
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.PersistentCookieJar
import app.kiro.voice.Origin
import app.kiro.voice.local.ModelStore
import app.kiro.voice.local.SpeechModels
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import kotlinx.coroutines.cancel
import java.io.RandomAccessFile
import java.util.Collections

/**
 * 0.9.2, part B of the crash hunt: the REAL application and the REAL MainActivity in the state of Günther's phone after the
 * update from 0.8.2 - signed in, old settings (none of the 0.9 keys), "Hey Kiro" on / mode "Immer", app lock on, local speech
 * recognition (default), another agent chosen last, a conversation already running at the start. Whatever happens on the
 * main thread or in a coroutine reaches the default handler below; the test fails on the first throwable.
 *
 * What a JVM cannot show (native code, Android 17) is not here: see the handoff of the card.
 */
open class GuentherStateApp(private val modelReady: Boolean, private val conversation: Boolean, private val lock: Boolean) : KiroApplication() {
    private object PlainBox : app.kiro.data.SecureBox {
        override fun seal(plain: String) = plain
        override fun open(blob: String): String? = blob
    }

    // The Keystore of a JVM is not the phone's: the cookie box is a plain one in both places (seed and container).
    override fun newContainer() = AppContainer(this, box = PlainBox)

    // Robolectric builds the configured class with its no-arg constructor: the variants are subclasses.
    override fun onCreate() {
        seed()
        super.onCreate()
        if (conversation) {
            // The activation word or a service started a conversation before the activity existed.
            val started = container.talk.begin("willie", Origin.WAKE)
            if (!started) {
                val why = runCatching { container.voiceFactory(container.session.value!!, container.scope) }
                error("Gespräch beim Start liess sich nicht aufbauen: session=${container.session.value != null} kit=${why.exceptionOrNull()?.stackTraceToString()?.take(1500)}")
            }
        }
    }

    companion object {
        /** The home server of the test: answers like a gateway that has a running chat of the agent "willie". */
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
                                val result = when (method) {
                                    "client.capabilities" -> """{"server_requests":["approval","clarify"]}"""
                                    "session.list" -> """{"sessions":[]}"""
                                    "session.resume" -> """{"session_id":"local-9","stored_session_id":"local-9","messages":[],"message_count":0,"running":true,
                                        "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub-9","revision":1,"execution_generation":1,
                                        "pending":[],"prompts":[],"info":{"provider":"p","model":"m","reasoning_effort":"low"}}"""
                                    "session.transcript" -> """{"rows":[]}"""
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

    private fun seed() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        shadowOf(this).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        // Settings as 0.8.2 left them: only keys that already existed then.
        getSharedPreferences("kiro_settings", Context.MODE_PRIVATE).edit()
            .putString("server_url", server.url("/").toString().trimEnd('/')).putBoolean("wake_enabled", true).putString("wake_mode", "always").putString("wake_threshold", "low")
            .putBoolean("lock_enabled", lock)
            .putString("selected_contact", "willie").putString("last_session_willie", "local-9").putString("last_session_default", "local-1")
            .putBoolean("show_tool_calls", false).putBoolean("talk_hands_free", true).putBoolean("talk_barge_in", true) // the 0.8.2 default was true
            .putBoolean("push_enabled", true).putBoolean("actions_enabled", true).putBoolean("notification_permission_asked", true)
            .commit()
        // Signed in: a session cookie in the Keystore box.
        val jar = PersistentCookieJar(getSharedPreferences("kiro_session", Context.MODE_PRIVATE), PlainBox)
        val url = server.url("/")
        val exp = System.currentTimeMillis() + 86_400_000
        jar.saveFromResponse(url, listOf(
            Cookie.Builder().name("hermes_session_at").value("abc").hostOnlyDomain(server.hostName).path("/").expiresAt(exp).build(),
            Cookie.Builder().name("hermes_session_rt").value("def").hostOnlyDomain(server.hostName).path("/").expiresAt(exp).build(),
        ))
        if (modelReady) {
            // The default model "on disk" (sparse files of the exact size: nothing is really written).
            val store = ModelStore(File(filesDir, "stt"))
            val m = SpeechModels.default
            store.dir(m).mkdirs()
            for (f in m.files) RandomAccessFile(File(store.dir(m), f.name), "rw").use { it.setLength(f.bytes) }
            store.markReady(m)
        }
    }
}

class AppMissingConversationLock : GuentherStateApp(modelReady = false, conversation = true, lock = true)
class AppReadyConversationLock : GuentherStateApp(modelReady = true, conversation = true, lock = true)
class AppReadyConversationOpen : GuentherStateApp(modelReady = true, conversation = true, lock = false)
class AppMissingConversationOpen : GuentherStateApp(modelReady = false, conversation = true, lock = false)
class AppMissingPlain : GuentherStateApp(modelReady = false, conversation = false, lock = false)
class AppReadyPlain : GuentherStateApp(modelReady = true, conversation = false, lock = false)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
open class StartupLikeGuentherTest {
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())

    init {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    // One @After (JUnit does not order several): look for a crash first, then tear the real app down. A conversation that stays
    // open keeps its audio and socket loops running for the rest of the JVM and starves the other tests (CI: LiveTalkFlowTest
    // timed out on a 2-core runner, never on a bigger machine).
    @After fun noCrashThenTearDown() {
        try {
            compose.waitForIdle()
            Thread.sleep(300) // IO coroutines of the start (inbox, models, outbox) get their turn
            compose.waitForIdle()
            assertTrue("Absturz beim Start: " + crashes.joinToString("\n---\n") { it.stackTraceToString().take(1500) }, crashes.isEmpty())
        } finally {
            val container = runCatching { app().container }.getOrNull()
            runCatching { container?.talk?.end() }
            runCatching { container?.scope?.cancel() }
            File(app().filesDir, "stt").deleteRecursively() // sparse, but the JVM's temp dir is small on some machines
        }
    }

    private fun app() = ApplicationProvider.getApplicationContext<Application>() as KiroApplication

    @Test @Config(application = AppMissingPlain::class)
    fun `0_8_2 prefs, signed in, other agent, Hey Kiro always, model missing`() {
        compose.waitForIdle()
        assertEquals("willie", app().container.settings.selectedContact)
        val tree = compose.onRoot().printToString(maxDepth = 30)
        assertTrue(tree, "Willie" in tree)
    }

    @Test @Config(application = AppReadyPlain::class)
    fun `same with the model on the phone`() {
        compose.waitForIdle()
        assertTrue(app().container.speechModels.isReady(SpeechModels.default))
    }

    @Test @Config(application = AppMissingConversationLock::class)
    fun `app lock on and a conversation already running, model missing`() {
        compose.waitForIdle()
    }

    @Test @Config(application = AppReadyConversationLock::class)
    fun `app lock on and a conversation already running, model ready`() {
        compose.waitForIdle()
    }

    @Test @Config(application = AppReadyConversationOpen::class)
    fun `conversation window open at the start, local model ready`() {
        compose.waitForIdle()
        assertTrue(app().container.talk.active)
    }

    @Test @Config(application = AppMissingConversationOpen::class)
    fun `conversation window open at the start, local model missing (download starts by itself)`() {
        compose.waitForIdle()
        assertTrue(app().container.talk.active)
    }
}

/** The same states on the target SDK of the app (Android 16 = API 36, the newest the JVM has) and on a narrow screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-xxhdpi")
class StartupLikeGuentherApi36Test : StartupLikeGuentherTest()
