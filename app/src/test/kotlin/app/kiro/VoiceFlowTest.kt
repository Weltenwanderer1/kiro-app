package app.kiro

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.WindowManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToString
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.Settings
import app.kiro.voice.Speaker
import app.kiro.voice.SpeakerEvent
import app.kiro.voice.SpeakerSession
import app.kiro.voice.TalkIntent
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
import java.util.Collections

/**
 * The talk mode inside the real activity against a scripted gateway: the microphone button, the permission request,
 * the shortcut / tile intent, leaving the app, and a spoken turn reaching the gateway as `voice_turn`.
 * Microphone and speaker are fakes; what they really do on the S25 can only be tested on the phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class VoiceFlowTest {
    private val server = MockWebServer()
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
    private val rpc = Collections.synchronizedList(mutableListOf<String>())

    private class FakeListener : VoiceListener {
        var starts = 0; var cancels = 0; var releases = 0
        var sink: ((VoiceEvent) -> Unit)? = null
        override fun start(sink: (VoiceEvent) -> Unit) { starts++; this.sink = sink }
        override fun finish() = Unit
        override fun cancel() { cancels++ }
        override fun release() { releases++ }
    }

    private class FakeSpeaker : Speaker {
        override fun open(onEvent: (SpeakerEvent) -> Unit) = object : SpeakerSession {
            override fun feed(text: String) = Unit
            override fun end() = Unit
            override fun cancel() = Unit
        }
    }

    private val listener = FakeListener()

    init {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
        Settings(ctx).as0912Owner().apply {
            setLastSession("default", "local-1")
            setLastSession("batman", "local-1")
            selectedContact = "batman" // the shortcut must land in Kiro's chat whatever was open
            lockEnabled = false
        }
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val resumeJson = """{"session_id":"local-1","stored_session_id":"local-1","messages":[],"message_count":0,"running":false,
        "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub1","revision":1,"execution_generation":1,
        "pending":[],"prompts":[],"info":{"provider":"claude-subscription-directsdk-experimental","model":"claude-sonnet-5-5[1m]"}}"""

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
            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
            val method = Regex("\"method\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            rpc += text
            val result = when (method) {
                "client.capabilities" -> """{"server_requests":["approval","clarify"]}"""
                "session.list" -> """{"sessions":[]}"""
                "model.options" -> """{"provider":"x","model":"y","providers":[]}"""
                "session.resume" -> resumeJson
                "session.transcript" -> """{"rows":[]}"""
                "prompt.submit" -> """{"admission_id":"a1","status":"streaming","sequence":1}"""
                else -> "{}"
            }
            webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun described(desc: String) = compose.onAllNodesWithContentDescription(desc).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
        try {
            compose.waitUntil(timeoutMs) { crashes.isNotEmpty() || cond() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("timeout waiting for $what; UI: ${runCatching { compose.onRoot().printToString(1800) }.getOrElse { it.toString() }}", e)
        }
        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
    }

    private val container get() = (compose.activity.application as KiroApplication).container

    /** Logs in through the real UI and waits until the chat of the selected contact is ready. */
    private fun signIn() {
        compose.onNodeWithText("Server").performTextReplacement(server.url("/").toString().trimEnd('/'))
        compose.onNodeWithText("Benutzername").performTextReplacement("admin")
        compose.onNodeWithText("Passwort").performTextReplacement("geheim")
        compose.onNodeWithText("Anmelden").performClick()
        waitFor("login to finish") { !shown("Anmelden") }
        container.voiceFactory = { _, _ -> VoiceKit(listener, FakeSpeaker()) }
        compose.runOnUiThread { container.onForeground() }
        repeat(20) { Thread.sleep(100); compose.waitForIdle() }
    }

    private fun dbg(block: () -> Unit) {
        try { block() } catch (t: Throwable) { java.io.File(System.getenv("TMPDIR") ?: "/tmp", "dbg.txt").writeText(t.stackTraceToString()); throw t }
    }

    private fun grantMic() = shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)

    private fun keepScreenOn() = compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0

    @Test
    fun micButtonOpensTheTalkModeAndEndingFreesTheMicrophone() {
        signIn()
        grantMic()
        waitFor("microphone button") { described("Mit Batman sprechen") }
        compose.onNodeWithContentDescription("Mit Batman sprechen").performClick()
        waitFor("talk mode") { shown("Ich höre …") }
        assertEquals(1, listener.starts)
        assertTrue("screen stays on while talking", keepScreenOn())
        assertTrue(shown("Freihändig"))
        assertTrue(shown("Reinreden unterbricht"))
        assertFalse("barge-in is off by default (0.9.1)", container.settings.talkBargeIn)

        compose.onNodeWithText("Beenden").performClick()
        waitFor("talk mode gone") { !shown("Ich höre …") }
        assertEquals("microphone released", 1, listener.releases)
        assertFalse("screen may sleep again", keepScreenOn())
        assertTrue(crashes.isEmpty())
    }

    @Test
    fun withoutPermissionTheRequestComesFirstAndRefusalExplainsWhy() {
        signIn()
        waitFor("microphone button") { described("Mit Batman sprechen") }
        compose.onNodeWithContentDescription("Mit Batman sprechen").performClick()
        compose.waitForIdle()
        val req = shadowOf(compose.activity).lastRequestedPermission
        assertEquals("the permission is requested at the first tap", Manifest.permission.RECORD_AUDIO, req?.requestedPermissions?.singleOrNull())
        assertFalse("no talk mode before the permission", shown("Ich höre …"))
        assertEquals(0, listener.starts)

        // the user says no
        compose.runOnUiThread { compose.activity.onRequestPermissionsResult(req!!.requestCode, req.requestedPermissions, intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED)) }
        waitFor("explanation") { shown("Einstellungen") }
        assertTrue(shown("Zum Sprechen braucht Kiro das Mikrofon. Es ist nur offen, solange der Gesprächsmodus zu sehen ist."))
        assertEquals("the microphone was never opened", 0, listener.starts)

        // second try: yes
        grantMic()
        compose.onNodeWithContentDescription("Mit Batman sprechen").performClick()
        waitFor("talk mode after granting") { shown("Ich höre …") }
        assertEquals(1, listener.starts)
    }

    @Test
    fun shortcutAndTileIntentLandInTheKiroChatsTalkMode() {
        signIn()
        grantMic()
        waitFor("batman chat") { described("Mit Batman sprechen") }

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val shortcut = ShortcutManagerCompat.getDynamicShortcuts(ctx).single { it.id == "talk" }
        assertEquals("Mit Kiro sprechen", shortcut.longLabel.toString())
        assertEquals(TalkIntent.ACTION, shortcut.intent.action)
        assertEquals(MainActivity::class.java.name, shortcut.intent.component?.className)

        compose.activityRule.scenario.onActivity { it.handleIntent(TalkIntent.create(ctx)) }
        waitFor("talk mode in Kiro's chat") { shown("Ich höre …") }
        assertTrue("the Kiro contact, not the one that was open", shown("Kiro"))
        assertEquals(1, listener.starts)
        assertTrue(crashes.isEmpty())
        compose.onNodeWithText("Beenden").performClick()
        waitFor("talk mode gone") { !shown("Ich höre …") }
        assertEquals(1, listener.releases)
    }

    private fun assistIntent(action: String) = android.content.Intent(action).setClassName(compose.activity.packageName, MainActivity::class.java.name)

    /** Gives a tapped-away conversation a moment to (not) start: nothing may happen by itself after the unlock. */
    private fun settle() = repeat(10) { Thread.sleep(100); compose.waitForIdle() }

    @Test
    fun assistantKeyAndHeadsetStartTheTalkModeWhenNothingIsLocked() {
        for (action in listOf(android.content.Intent.ACTION_ASSIST, android.content.Intent.ACTION_VOICE_COMMAND)) {
            listener.starts = 0
            signInOnce()
            grantMic()
            container.deviceLocked = { false }
            compose.activityRule.scenario.onActivity { it.handleIntent(assistIntent(action)) }
            waitFor("talk mode from $action") { shown("Ich höre …") }
            assertEquals(1, listener.starts)
            assertTrue("the Kiro contact", shown("Kiro"))
            compose.onNodeWithText("Beenden").performClick()
            waitFor("talk mode gone") { !shown("Ich höre …") }
        }
        assertTrue(crashes.isEmpty())
    }

    @Test
    fun assistantKeyWithALockedPhoneOnlyUnlocksAndNeverStartsAConversation() {
        signInOnce()
        grantMic()
        container.deviceLocked = { true }
        compose.activityRule.scenario.onActivity { it.handleIntent(assistIntent(android.content.Intent.ACTION_ASSIST)) }
        settle()
        assertFalse("no conversation behind the lock", shown("Ich höre …"))
        assertEquals("the microphone was never opened", 0, listener.starts)
        // the phone gets unlocked afterwards: still nothing starts by itself
        container.deviceLocked = { false }
        compose.runOnUiThread { container.onForeground() }
        settle()
        assertFalse(shown("Ich höre …"))
        assertEquals(0, listener.starts)
        // the same for the headset's long press
        container.deviceLocked = { true }
        compose.activityRule.scenario.onActivity { it.handleIntent(assistIntent(android.content.Intent.ACTION_VOICE_COMMAND)) }
        settle()
        assertFalse(shown("Ich höre …"))
        assertEquals(0, listener.starts)
        assertTrue(crashes.isEmpty())
    }

    @Test
    fun assistantKeyBehindTheAppLockOnlyUnlocksToo() {
        signInOnce()
        grantMic()
        container.deviceLocked = { false }
        // The fingerprint lock is on and would ask right now (the state the app is in after its grace time).
        container.settings.lockEnabled = true
        val f = app.kiro.lock.AppLock::class.java.getDeclaredField("_locked").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") (f.get(container.lock) as kotlinx.coroutines.flow.MutableStateFlow<Boolean>).value = true
        assertTrue(container.lock.needsUnlock())
        compose.activityRule.scenario.onActivity { it.handleIntent(assistIntent(android.content.Intent.ACTION_ASSIST)) }
        settle()
        assertFalse("no conversation while the app lock asks", shown("Ich höre …"))
        assertEquals(0, listener.starts)
        // The fingerprint succeeds afterwards: the unlock is all the key did; no conversation is waiting behind it.
        compose.runOnUiThread { container.lock.unlock() }
        settle()
        assertFalse("nothing starts by itself after the unlock", shown("Ich höre …"))
        assertEquals(0, listener.starts)
        container.settings.lockEnabled = false
    }

    private var signedIn = false
    private fun signInOnce() { if (!signedIn) { signIn(); signedIn = true } }

    private class FakeLink(override var foreground: Boolean) : app.kiro.voice.ServiceLink {
        var asked = 0
        override fun ensureRunning() { asked++ }
    }

    @Test
    fun withoutTheMicrophoneServiceLeavingTheAppStillEndsTheTalkModeAndFreesTheMicrophone() {
        val link = FakeLink(foreground = false) // Android refused the service: no microphone behind the screen
        container.serviceLink = link
        signIn()
        grantMic()
        waitFor("microphone button") { described("Mit Batman sprechen") }
        compose.onNodeWithContentDescription("Mit Batman sprechen").performClick()
        waitFor("talk mode") { shown("Ich höre …") }
        assertEquals("the service is asked for while the app is visible", 1, link.asked)

        compose.runOnUiThread { container.onBackground() } // home button / screen off
        compose.waitForIdle()
        waitFor("microphone released") { listener.releases == 1 }
        assertTrue(listener.cancels >= 1)
        assertFalse(container.talk.active)
    }

    @Test
    fun withTheMicrophoneServiceTheConversationCarriesOnWhenTheAppLeavesTheScreenAndBeendenEndsIt() {
        val link = FakeLink(foreground = true)
        container.serviceLink = link
        signIn()
        grantMic()
        waitFor("microphone button") { described("Mit Batman sprechen") }
        compose.onNodeWithContentDescription("Mit Batman sprechen").performClick()
        waitFor("talk mode") { shown("Ich höre …") }

        compose.runOnUiThread { container.onBackground() }
        compose.waitForIdle()
        assertTrue("still going: the microphone stays open", container.talk.active)
        assertEquals(0, listener.releases)

        // Back on screen it is the same conversation: no second microphone start.
        compose.runOnUiThread { container.onForeground() }
        compose.waitForIdle()
        assertTrue(shown("Ich höre …"))
        assertEquals(1, listener.starts)

        compose.onNodeWithText("Beenden").performClick()
        waitFor("talk mode gone") { !shown("Ich höre …") }
        assertEquals(1, listener.releases)
        assertFalse(container.talk.active)
    }

    @Test
    fun aSpokenTurnReachesTheGatewayAsVoiceTurn() {
        signIn()
        grantMic()
        waitFor("microphone button") { described("Mit Batman sprechen") }
        compose.onNodeWithContentDescription("Mit Batman sprechen").performClick()
        waitFor("talk mode") { shown("Ich höre …") }

        compose.runOnUiThread { listener.sink!!(VoiceEvent.Heard("Wie wird das Wetter morgen")) }
        waitFor("prompt.submit") { synchronized(rpc) { rpc.any { "\"method\":\"prompt.submit\"" in it } } }
        val submit = synchronized(rpc) { rpc.first { "\"method\":\"prompt.submit\"" in it } }
        assertTrue(submit, "\"voice_turn\":true" in submit)
        assertTrue(submit, "Wie wird das Wetter morgen" in submit)
        assertFalse("not an interruption", "\"interrupted\"" in submit)
        waitFor("thinking") { shown("Denkt nach …") || shown("Ich höre …") }
        assertTrue(synchronized(rpc) { rpc.none { "config.set" in it } })
    }
}
