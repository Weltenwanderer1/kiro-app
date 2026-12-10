package app.kiro

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToString
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.Settings
import app.kiro.voice.Speaker
import app.kiro.voice.SpeakerEvent
import app.kiro.voice.SpeakerSession
import app.kiro.voice.VoiceEvent
import app.kiro.voice.VoiceKit
import app.kiro.voice.VoiceListener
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
import kotlinx.coroutines.launch
import java.util.Collections

/**
 * 0.9 "Live-Gespräch starten" in the real activity against a scripted gateway: the button creates a NEW session of the agent on
 * screen, sets the live model and depth on that session only (`session.mutate`, never `config.set`), opens the talk mode,
 * and does not interrupt a turn that runs in the chat shown before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class LiveTalkFlowTest {
    private val server = MockWebServer()
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
    private val rpc = Collections.synchronizedList(mutableListOf<String>())
    private val mockLog = Collections.synchronizedList(mutableListOf<String>())

    private class FakeListener : VoiceListener {
        var starts = 0
        override fun start(sink: (VoiceEvent) -> Unit) { starts++ }
        override fun finish() = Unit
        override fun cancel() = Unit
        override fun release() = Unit
    }

    private class FakeSpeaker : Speaker {
        override fun open(onEvent: (SpeakerEvent) -> Unit) = object : SpeakerSession {
            override fun feed(text: String) = Unit
            override fun end() = Unit
            override fun cancel() = Unit
        }
    }

    private val listener = FakeListener()
    private val claude = "claude-subscription-directsdk-experimental"

    /** `running` of the resumed chat: true = a turn is going on in the chat that is open before the button is tapped. */
    @Volatile private var oldChatRunning = false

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
            liveModel = null
        }
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val catalogJson = """{"provider":"$claude","model":"claude-sonnet-5-5[1m]","providers":[
        {"slug":"$claude","name":"Claude","authenticated":true,"is_current":true,
         "models":["claude-sonnet-5-5[1m]","claude-opus-5-5[1m]","claude-haiku-5-5[1m]"]},
        {"slug":"mistral","name":"mistral","authenticated":true,"aliases":["custom:mistral","mistral"],
         "models":["deepseek-v4-1-flash-1017","mistral-large-4"]}]}"""

    private fun session(id: String, running: Boolean) = """{"session_id":"$id","stored_session_id":"$id","messages":[],"message_count":0,"running":$running,
        "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub-$id","revision":1,"execution_generation":1,
        "pending":[],"prompts":[],"info":{"provider":"$claude","model":"claude-sonnet-5-5[1m]","reasoning_effort":"high"}}"""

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
            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: run { mockLog += "no id: ${text.take(120)}"; return }
            val method = Regex("\"method\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            rpc += text
            val result = when (method) {
                "client.capabilities" -> """{"server_requests":["approval","clarify"]}"""
                "session.list" -> """{"sessions":[]}"""
                "model.options" -> catalogJson
                "session.resume" -> session("local-1", oldChatRunning)
                "session.create" -> session("local-2", false)
                "session.transcript" -> """{"rows":[]}"""
                "prompt.submit" -> """{"admission_id":"a1","status":"streaming","sequence":1}"""
                "session.mutate" -> {
                    val op = Regex("\"operation\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                    val sid = Regex("\"session_id\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                    val rev = Regex("\"expected_revision\":(\\d+)").find(text)!!.groupValues[1].toLong() + 1
                    val gen = Regex("\"expected_generation\":(\\d+)").find(text)!!.groupValues[1].toLong() + 1
                    val tail = if (op == "model") {
                        val m = Regex("\"model\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                        val p = Regex("\"provider\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                        ""","model":"$m","provider":"$p""""
                    } else if (op == "delete") {
                        ""
                    } else {
                        ""","effort":"${Regex("\"effort\":\"([^\"]+)\"").find(text)!!.groupValues[1]}""""
                    }
                    """{"session_id":"$sid","revision":$rev,"execution_generation":$gen,"operation":"$op"$tail}"""
                }
                else -> "{}"
            }
            val sent = webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
            mockLog += "reply $id $method sent=$sent"
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { mockLog += "closing $code $reason" }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { mockLog += "failure $t" }
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun described(desc: String) = compose.onAllNodesWithContentDescription(desc).fetchSemanticsNodes().isNotEmpty()
    private val container get() = (compose.activity.application as KiroApplication).container

    private fun waitFor(what: String, timeoutMs: Long = 40_000, cond: () -> Boolean) {
        try {
            compose.waitUntil(timeoutMs) { crashes.isNotEmpty() || cond() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("timeout waiting for $what; rpc: ${synchronized(rpc) { rpc.map { it.take(110) } }}\nmock: ${synchronized(mockLog) { mockLog.toList() }}\nUI: ${runCatching { compose.onRoot().printToString(1800) }.getOrElse { it.toString() }}", e)
        }
        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
    }

    private fun signIn() {
        compose.onNodeWithText("Server").performTextReplacement(server.url("/").toString().trimEnd('/'))
        compose.onNodeWithText("Benutzername").performTextReplacement("admin")
        compose.onNodeWithText("Passwort").performTextReplacement("geheim")
        compose.onNodeWithText("Anmelden").performClick()
        waitFor("login to finish") { !shown("Anmelden") }
        container.voiceFactory = { _, _ -> VoiceKit(listener, FakeSpeaker()) }
        compose.runOnUiThread { container.onForeground() }
        repeat(20) { Thread.sleep(100); compose.waitForIdle() }
        waitFor("the live button") { described("Live-Gespräch starten") }
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    private fun calls(method: String) = synchronized(rpc) { rpc.filter { "\"method\":\"$method\"" in it } }
    private fun mutates() = calls("session.mutate")

    @Test
    fun theButtonStartsANewSessionWithHaikuAndLowDepthAndOpensTheTalkMode() {
        signIn()
        assertEquals("no session is created by opening the app", 0, calls("session.create").size)
        compose.onNodeWithContentDescription("Live-Gespräch starten").performClick()

        waitFor("talk mode") { shown("Ich höre …") }
        waitFor("model and depth set") { mutates().size == 2 }
        assertEquals("a NEW session", 1, calls("session.create").size)
        val (model, depth) = mutates()
        assertTrue(model, "\"operation\":\"model\"" in model && "\"model\":\"claude-haiku-5-5[1m]\"" in model && "\"provider\":\"$claude\"" in model)
        assertTrue(depth, "\"operation\":\"reasoning\"" in depth && "\"effort\":\"low\"" in depth)
        assertTrue("on the new session, not on the old one", "\"session_id\":\"local-2\"" in model && "\"session_id\":\"local-2\"" in depth)
        assertEquals("per session only: never config.set", 0, synchronized(rpc) { rpc.count { "config.set" in it } })
        assertEquals(1, listener.starts)
        // The answer to the second request is applied a moment after the request itself went out.
        waitFor("depth applied") { container.session.value!!.hub.controller("default").state.value.chat.selection.effort == "low" }
        val c = container.session.value!!.hub.controller("default").state.value
        assertEquals("local-2", c.sessionId)
        assertEquals("claude-haiku-5-5[1m]", c.chat.selection.model)
        assertEquals("low", c.chat.selection.effort)
        assertEquals("nothing is sent before the user speaks", 0, calls("prompt.submit").size)
        assertTrue(crashes.isEmpty())
    }

    @Test
    fun theModelAndDepthFromTheSettingsAreUsed() {
        container.settings.setLiveModel(app.kiro.protocol.ModelOption("mistral", "mistral-large-4"))
        container.settings.liveEffort = "medium"
        signIn()
        // The settings are resolved against the server's model list: let it arrive first (a loaded machine can be slow here).
        waitFor("model list") { container.session.value?.hub?.controller("default")?.catalog?.value?.catalog != null }
        compose.onNodeWithContentDescription("Live-Gespräch starten").performClick()
        waitFor("talk mode") { shown("Ich höre …") }
        waitFor("model and depth set") { mutates().size == 2 }
        val (model, depth) = mutates()
        assertTrue(model, "\"model\":\"mistral-large-4\"" in model && "\"provider\":\"mistral\"" in model)
        assertTrue(depth, "\"effort\":\"medium\"" in depth)
    }

    @Test
    fun aModelTheServerNoLongerOffersFallsBackToTheServerDefaultAndSaysSo() {
        container.settings.liveModel = "$claude|claude-haiku-4-0"
        signIn()
        compose.onNodeWithContentDescription("Live-Gespräch starten").performClick()
        waitFor("talk mode") { shown("Ich höre …") }
        waitFor("the notice") { shown("„claude-haiku-4-0“ gibt es am Server nicht mehr – das Live-Gespräch nutzt das Standardmodell.") }
        waitFor("depth set") { mutates().isNotEmpty() }
        assertEquals("only the depth: the model stays the server's default", 1, mutates().size)
        assertTrue(mutates().single(), "\"operation\":\"reasoning\"" in mutates().single())
        assertEquals(1, calls("session.create").size)
    }

    @Test
    fun aTurnRunningInTheChatShownBeforeIsNotInterrupted() {
        oldChatRunning = true
        signIn()
        waitFor("the old chat is running") { container.session.value!!.hub.controller("default").state.value.chat.running }
        compose.onNodeWithContentDescription("Live-Gespräch starten").performClick()
        waitFor("talk mode") { shown("Ich höre …") }
        waitFor("model and depth set") { mutates().size == 2 }
        assertEquals("the live chat is a second, independent session", 1, calls("session.create").size)
        assertEquals("the running turn was not interrupted", 0, calls("session.interrupt").size)
        assertFalse("the new chat is not running", container.session.value!!.hub.controller("default").state.value.chat.running)
    }

    @Test
    fun theFirstSpokenSentenceGoesIntoTheNewSessionAfterModelAndDepth() {
        signIn()
        compose.onNodeWithContentDescription("Live-Gespräch starten").performClick()
        waitFor("talk mode") { shown("Ich höre …") }
        waitFor("model and depth set") { mutates().size == 2 }
        // Not runBlocking: `send` waits for the main thread, which the test thread is (Robolectric); that can deadlock the whole run.
        container.scope.launch { container.session.value!!.hub.controller("default").send("Wie spät ist es?", emptyList(), app.kiro.protocol.VoiceTurn(interrupted = false)) }
        waitFor("submit") { calls("prompt.submit").isNotEmpty() }
        val submit = calls("prompt.submit").single()
        assertTrue(submit, "\"session_id\":\"local-2\"" in submit)
        val order = synchronized(rpc) { rpc.mapNotNull { Regex("\"method\":\"([^\"]+)\"").find(it)?.groupValues?.get(1) } }
        assertTrue(order.toString(), order.indexOf("session.create") < order.indexOf("session.mutate") && order.lastIndexOf("session.mutate") < order.indexOf("prompt.submit"))
    }

    @Test
    fun endingTheLiveTalkWithoutAWordRemovesTheEmptyChatAgain() {
        signIn()
        compose.onNodeWithContentDescription("Live-Gespräch starten").performClick()
        waitFor("talk mode") { shown("Ich höre …") }
        waitFor("model and depth set") { mutates().size == 2 }
        compose.onNodeWithText("Beenden").performClick()
        waitFor("talk mode gone") { !shown("Ich höre …") }
        waitFor("the empty chat is deleted") { mutates().size == 3 }
        assertTrue(mutates()[2], "\"operation\":\"delete\"" in mutates()[2] && "\"session_id\":\"local-2\"" in mutates()[2])
        waitFor("a draft again") { container.session.value!!.hub.controller("default").state.value.sessionId == null }
    }

    @Test
    fun endingAfterASpokenSentenceKeepsTheChat() {
        signIn()
        compose.onNodeWithContentDescription("Live-Gespräch starten").performClick()
        waitFor("talk mode") { shown("Ich höre …") }
        waitFor("model and depth set") { mutates().size == 2 }
        // Not runBlocking: `send` waits for the main thread, which the test thread is (Robolectric) - that deadlocked the gate.
        container.scope.launch { container.session.value!!.hub.controller("default").send("Hallo", emptyList(), app.kiro.protocol.VoiceTurn(interrupted = false)) }
        waitFor("the spoken sentence is sent") { calls("prompt.submit").isNotEmpty() }
        compose.onNodeWithText("Beenden").performClick()
        waitFor("talk mode gone") { !shown("Ich höre …") }
        repeat(10) { Thread.sleep(100); compose.waitForIdle() }
        assertEquals("nothing deleted", 2, mutates().size)
        assertEquals("local-2", container.session.value!!.hub.controller("default").state.value.sessionId)
    }

    // ---- 0.9.7: "Hey Kiro" starts the very same live conversation (ChatHub.startLive), also without the button ----

    /**
     * Waits for a state the headless wake path reaches: no screen event drives it, so the main looper is pumped by hand (its clock is a
     * fake one: the 350 ms gap before listening only passes when it is advanced, `compose.waitUntil` does not do that here).
     */
    private fun waitWake(what: String, timeoutMs: Long = 40_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (crashes.isEmpty() && !cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timeout waiting for $what; rpc: ${synchronized(rpc) { rpc.map { it.take(110) } }}\nmock: ${synchronized(mockLog) { mockLog.toList() }}")
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
            Thread.sleep(10)
        }
        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
    }

    @Test
    fun heyKiroStartsANewLiveChatWithTheLiveModelAndDepthFromTheSettings() {
        container.settings.setLiveModel(app.kiro.protocol.ModelOption("mistral", "mistral-large-4"))
        container.settings.liveEffort = "medium"
        signIn()
        // The settings are resolved against the server's model list: let it arrive first (a loaded machine can be slow here).
        waitFor("model list") { container.session.value?.hub?.controller("default")?.catalog?.value?.catalog != null }
        assertEquals(0, calls("session.create").size)
        compose.runOnUiThread { assertTrue(container.beginWakeConversation()) }

        waitWake("model and depth set") { mutates().size == 2 }
        assertEquals("a NEW session, not the chat that was open", 1, calls("session.create").size)
        val (model, depth) = mutates()
        assertTrue(model, "\"operation\":\"model\"" in model && "\"model\":\"mistral-large-4\"" in model && "\"provider\":\"mistral\"" in model)
        assertTrue(depth, "\"operation\":\"reasoning\"" in depth && "\"effort\":\"medium\"" in depth)
        assertTrue("on the new session", "\"session_id\":\"local-2\"" in model && "\"session_id\":\"local-2\"" in depth)
        assertEquals("per session only: never config.set", 0, synchronized(rpc) { rpc.count { "config.set" in it } })
        waitWake("listening") { listener.starts == 1 }
        assertEquals("local-2", container.session.value!!.hub.controller("default").state.value.sessionId)
        assertEquals("nothing is sent before the user speaks", 0, calls("prompt.submit").size)
        assertTrue(crashes.isEmpty())
    }

    @Test
    fun heyKiroWithTheDefaultSettingsUsesHaikuAndLowDepth() {
        signIn()
        compose.runOnUiThread { assertTrue(container.beginWakeConversation()) }
        waitWake("model and depth set") { mutates().size == 2 }
        val (model, depth) = mutates()
        assertTrue(model, "\"model\":\"claude-haiku-5-5[1m]\"" in model)
        assertTrue(depth, "\"effort\":\"low\"" in depth)
    }

    @Test
    fun endingAHeyKiroConversationWithoutAWordRemovesTheEmptyChatAgain() {
        signIn()
        compose.runOnUiThread { assertTrue(container.beginWakeConversation()) }
        waitWake("model and depth set") { mutates().size == 2 }
        waitWake("listening") { listener.starts == 1 }
        compose.runOnUiThread { container.talk.end() }
        waitWake("the empty chat is deleted") { mutates().size == 3 }
        assertTrue(mutates()[2], "\"operation\":\"delete\"" in mutates()[2] && "\"session_id\":\"local-2\"" in mutates()[2])
        waitWake("a draft again") { container.session.value!!.hub.controller("default").state.value.sessionId == null }
    }

    @Test
    fun heyKiroDoesNotInterruptATurnRunningInTheChatShownBefore() {
        oldChatRunning = true
        signIn()
        waitWake("the old chat is running") { container.session.value!!.hub.controller("default").state.value.chat.running }
        compose.runOnUiThread { assertTrue(container.beginWakeConversation()) }
        waitWake("model and depth set") { mutates().size == 2 }
        assertEquals(1, calls("session.create").size)
        assertEquals("the running turn was not interrupted", 0, calls("session.interrupt").size)
    }

    @Test
    fun heyKiroKeepsTheChatWhenSomethingWasSaid() {
        signIn()
        compose.runOnUiThread { assertTrue(container.beginWakeConversation()) }
        waitWake("model and depth set") { mutates().size == 2 }
        waitWake("listening") { listener.starts == 1 }
        container.scope.launch { container.session.value!!.hub.controller("default").send("Hallo", emptyList(), app.kiro.protocol.VoiceTurn(interrupted = false)) }
        waitWake("the spoken sentence is sent") { calls("prompt.submit").isNotEmpty() }
        compose.runOnUiThread { container.talk.end() }
        repeat(10) { Thread.sleep(100); compose.waitForIdle() }
        assertEquals("nothing deleted", 2, mutates().size)
        assertEquals("local-2", container.session.value!!.hub.controller("default").state.value.sessionId)
    }
}
