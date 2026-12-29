package app.kiro.car

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToString
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import app.kiro.KiroApplication
import app.kiro.as0912Owner
import app.kiro.MainActivity
import app.kiro.data.Settings
import kotlinx.coroutines.launch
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
 * The Android Auto reply path in the real app against a scripted gateway, without a screen: a reply from the notification goes into
 * the session of THAT notification as a spoken turn, Kiro's answer comes back as the next message of the same conversation (one
 * notification, no duplicate), mark-as-read clears it, and with the app in front nothing is posted. The car itself (showing,
 * reading aloud, hearing the reply) can only be tried in the car.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class CarFlowTest {
    private val server = MockWebServer()
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
    private val rpc = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var socket: WebSocket? = null
    @Volatile private var submitFails = false
    private val replies = Collections.synchronizedList(mutableListOf<String>())
    private var seq = 0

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
        }
        shadowOf(ctx as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun session(id: String) = """{"session_id":"$id","stored_session_id":"$id","messages":[],"message_count":0,"running":false,
        "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub-$id","revision":1,"execution_generation":1,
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
            socket = webSocket
            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
            val method = Regex("\"method\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            rpc += text
            if (method == "prompt.submit" && submitFails) {
                webSocket.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"nicht erreichbar"}}""")
                return
            }
            val sid = Regex("\"session_id\":\"([^\"]+)\"").find(text)?.groupValues?.get(1) ?: "local-1"
            val result = when (method) {
                "client.capabilities" -> """{"server_requests":["approval","clarify"]}"""
                "session.list" -> """{"sessions":[]}"""
                "model.options" -> """{"provider":"x","model":"y","providers":[]}"""
                "session.resume" -> session(sid)
                "session.transcript" -> """{"rows":[]}"""
                "prompt.submit" -> """{"admission_id":"a1","status":"streaming","sequence":1}"""
                else -> "{}"
            }
            val sentOk = webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
            replies += "$method->$sentOk"
        }
    }

    @After fun tearDown() {
        container.push.stop()
        runCatching { server.shutdown() }
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private val container get() = (compose.activity.application as KiroApplication).container
    private val nm get() = compose.activity.getSystemService(NotificationManager::class.java)
    private fun posted(): List<Notification> = shadowOf(nm).allNotifications
    private fun calls(method: String) = synchronized(rpc) { rpc.filter { "\"method\":\"$method\"" in it } }
    private fun chat() = container.session.value!!.hub.controller("default").state.value.chat

    private fun waitFor(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        try {
            compose.waitUntil(timeoutMs) { crashes.isNotEmpty() || cond() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("timeout waiting for $what; ctrl: ${runCatching { Contacts3.all.map { c -> container.session.value?.hub?.controller(c)?.state?.value?.let { "${c}:${it.sessionId}/${it.error}/${it.loading}" } } }.getOrNull()} replies=${synchronized(replies) { replies.toList() }}; rpc: ${synchronized(rpc) { rpc.map { it.take(140) } }}\nUI: ${runCatching { compose.onRoot().printToString(1200) }.getOrElse { it.toString() }}", e)
        }
        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
    }

    private fun signIn() {
        compose.onNodeWithText("Server").performTextReplacement(server.url("/").toString().trimEnd('/'))
        compose.onNodeWithText("Benutzername").performTextReplacement("admin")
        compose.onNodeWithText("Passwort").performTextReplacement("geheim")
        compose.onNodeWithText("Anmelden").performClick()
        waitFor("login to finish") { !shown("Anmelden") }
        container.pushStarter = { }
        compose.runOnUiThread { container.onForeground() }
        repeat(30) { Thread.sleep(100); compose.waitForIdle() }
        assertTrue("gateway socket open", socket != null)
        waitFor("chat of local-1 open") { container.session.value?.hub?.controller("default")?.sessionId == "local-1" }
    }

    private fun away() = compose.runOnUiThread { container.onBackground() }

    private fun event(type: String, payload: String, session: String = "local-1") {
        socket!!.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"$session","seq":${++seq},"execution_generation":1,"admission_id":"a1","replay_epoch":"e1","payload":$payload}}""")
    }

    private fun answer(text: String, session: String = "local-1") {
        event("message.start", "{}", session)
        event("message.delta", """{"text":"$text","turn_id":"t$seq","segment":0,"offset":0}""", session)
        event("message.complete", """{"text":"$text","status":"complete"}""", session)
        event("session.info", """{"running":false}""", session)
    }

    private fun style(n: Notification) = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)!!
    private fun lines(n: Notification) = style(n).messages.map { it.person!!.name.toString() to it.text.toString() }

    private fun replyAction(n: Notification) =
        (0 until NotificationCompat.getActionCount(n)).map { NotificationCompat.getAction(n, it)!! }.first { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY }

    /** What the system (Android Auto) does: fires the reply's PendingIntent with the spoken text in the RemoteInput result. */
    private fun replyIntent(n: Notification, text: String): Intent {
        val a = replyAction(n)
        val intent = Intent(shadowOf(a.actionIntent).savedIntent)
        RemoteInput.addResultsToIntent(a.remoteInputs!!, intent, Bundle().apply { putCharSequence(CarNotifications.REPLY_KEY, text) })
        return intent
    }

    private fun fire(intent: Intent) {
        compose.runOnUiThread { CarReplyReceiver().onReceive(container.app, intent) }
        // Answers of the scripted gateway arrive on OkHttp's threads and are handed to the main thread: let them in (as signIn does).
        repeat(10) { Thread.sleep(50); compose.waitForIdle() }
    }

    private fun markReadIntent(n: Notification): Intent {
        val a = (0 until 10).mapNotNull { runCatching { NotificationCompat.getInvisibleActions(n)[it] }.getOrNull() }.first { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }
        return Intent(shadowOf(a.actionIntent).savedIntent)
    }

    // ---- the reply ----

    @Test fun aSpokenReplyGoesIntoTheNotificationsSessionAndTheAnswerComesBackAsTheNextMessage() {
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Soll ich den Termin verschieben?") }
        val first = posted().single()
        assertEquals(listOf("Kiro" to "Soll ich den Termin verschieben?"), lines(first))

        fire(replyIntent(first, "Ja bitte, auf Freitag"))
        waitFor("prompt.submit") { calls("prompt.submit").isNotEmpty() }
        val submit = calls("prompt.submit").single()
        assertTrue(submit, "\"session_id\":\"local-1\"" in submit)
        assertTrue(submit, "\"profile\":\"default\"" in submit)
        assertTrue(submit, "\"text\":\"Ja bitte, auf Freitag\"" in submit)
        assertTrue("marked as a spoken turn, so Hermes answers short and sayable: $submit", "\"voice_turn\":true" in submit)
        assertTrue("the connection is held until the answer is there", container.turns.holding.value)

        // what was said shows at once, in the same notification, without a new alert
        waitFor("the spoken line in the notification") { posted().singleOrNull()?.let { lines(it).size == 2 } == true }
        assertEquals(listOf("Kiro" to "Soll ich den Termin verschieben?", "Ich" to "Ja bitte, auf Freitag"), lines(posted().single()))
        assertTrue(posted().single().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)

        // Kiro's answer: the next message of the SAME conversation, one notification
        answer("Alles klar. Ich verschiebe ihn auf Freitag.")
        waitFor("the answer as a message") { posted().singleOrNull()?.let { lines(it).size == 3 } == true }
        val last = posted().single()
        assertEquals("Kiro" to "Alles klar. Ich verschiebe ihn auf Freitag.", lines(last).last())
        assertFalse("the answer alerts (the car reads it)", last.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals("one conversation, no second notification", 1, posted().size)
        waitFor("hold released") { !container.turns.holding.value }
        assertEquals("exactly one message was sent", 1, calls("prompt.submit").size)
    }

    @Test fun theReplyOfAnOlderNotificationOfAnotherSessionGoesThereAndNowhereElse() {
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("default", "local-9", "Die Steuer-Frage ist offen.") }
        fire(replyIntent(posted().single(), "Mach weiter"))
        waitFor("prompt.submit") { calls("prompt.submit").isNotEmpty() }
        val submit = calls("prompt.submit").single()
        assertTrue(submit, "\"session_id\":\"local-9\"" in submit)
        assertFalse("not into the chat that happened to be open", "\"session_id\":\"local-1\"" in submit)
        assertTrue("that session was opened first", calls("session.resume").any { "\"session_id\":\"local-9\"" in it })
        assertEquals("local-9", container.session.value!!.hub.controller("default").sessionId)
    }

    @Test fun actionsKeptFromAnOlderConversationNeverTouchTheNewerOne() {
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("default", "local-9", "Alte Frage.") }
        val old = posted().single()
        val keptReply = NotificationCompat.getAction(old, 0)!!.actionIntent
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Neue Frage.") }
        // Reading the old one leaves the new one alone.
        fire(markReadIntent(old))
        assertEquals("Neue Frage.", lines(posted().single()).last().second)
        // The reply still held for the old one goes to the old one.
        val filled = Intent(shadowOf(keptReply).savedIntent)
        androidx.core.app.RemoteInput.addResultsToIntent(
            arrayOf(androidx.core.app.RemoteInput.Builder(CarNotifications.REPLY_KEY).build()), filled,
            android.os.Bundle().apply { putCharSequence(CarNotifications.REPLY_KEY, "Fuer die alte") },
        )
        fire(filled)
        waitFor("prompt.submit") { calls("prompt.submit").isNotEmpty() }
        assertTrue(calls("prompt.submit").single(), "\"session_id\":\"local-9\"" in calls("prompt.submit").single())
    }

    @Test fun aReplyWithoutItsConversationIsRefusedInsteadOfGoingToTheOpenChat() {
        signIn()
        away()
        var sent: Boolean? = null
        compose.runOnUiThread { container.scope.launch { sent = container.replyFromNotification("default", null, "Wohin?") } }
        waitFor("answer") { sent != null }
        assertEquals(false, sent)
        assertEquals(0, calls("prompt.submit").size)
    }

    @Test fun eachContactAnswersIntoItsOwnProfile() {
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("willie", "local-5", "Neues Angebot gefunden.") }
        fire(replyIntent(posted().single(), "Zeig es mir"))
        waitFor("prompt.submit") { calls("prompt.submit").isNotEmpty() }
        val submit = calls("prompt.submit").single()
        assertTrue(submit, "\"profile\":\"willie\"" in submit && "\"session_id\":\"local-5\"" in submit)
    }

    @Test fun anEmptyReplyIsIgnored() {
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Hallo.") }
        fire(replyIntent(posted().single(), "   "))
        compose.waitForIdle(); Thread.sleep(300)
        assertEquals(0, calls("prompt.submit").size)
        assertEquals(1, lines(posted().single()).size)
    }

    // ---- mark as read ----

    @Test fun markAsReadClearsTheNotificationAndTheUnreadLinesWithoutAScreen() {
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Erste Nachricht.") }
        val n = posted().single()
        val intent = markReadIntent(n)
        assertEquals(CarNotifications.ACTION_MARK_READ, intent.action)
        fire(intent)
        compose.waitForIdle()
        assertTrue("notification gone", posted().isEmpty())
        assertTrue("no unread lines left", container.car.log.lines("default").isEmpty())
        // the next answer starts fresh: the heard message is not read again
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Zweite Nachricht.") }
        assertEquals(listOf("Kiro" to "Zweite Nachricht."), lines(posted().single()))
        assertEquals("nothing was sent to the server", 0, calls("prompt.submit").size)
        assertNull("no activity was started", shadowOf(compose.activity.application).nextStartedActivity.takeIf { it?.component?.className?.endsWith("CrashActivity") == true })
    }

    // ---- when the app posts replies: no duplicates in normal phone use ----

    @Test fun withTheAppInFrontNothingIsPostedAndAnOldNotificationGoesAwayWhenRepliedTo() {
        signIn()
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Alte Nachricht.") }
        val old = posted().single()
        fire(replyIntent(old, "Ich bin gerade in der App"))
        waitFor("prompt.submit") { calls("prompt.submit").isNotEmpty() }
        waitFor("old notification gone") { posted().isEmpty() }
        answer("Verstanden.")
        waitFor("answer in the chat") { chat().items.any { (it as? app.kiro.protocol.ChatItem.Assistant)?.text == "Verstanden." } }
        compose.waitForIdle(); Thread.sleep(300)
        assertTrue("the chat shows it live, so no notification: ${posted().map { lines(it) }}", posted().isEmpty())
    }

    @Test fun aTurnThatEndsInTheBackgroundGivesOneNotificationNotTwo() {
        signIn()
        event("message.start", "{}")
        waitFor("turn running") { chat().running }
        away()
        answer("Fertig.")
        waitFor("one notification") { posted().isNotEmpty() }
        compose.waitForIdle(); Thread.sleep(300)
        assertEquals("exactly one, and it is the conversation", 1, posted().size)
        assertEquals(listOf("Kiro" to "Fertig."), lines(posted().single()))
    }

    @Test fun comingBackToTheAppMarksEverythingRead() {
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Neu.") }
        compose.runOnUiThread { container.car.agentSaid("willie", "local-2", "Auch neu.") }
        assertEquals(2, posted().size)
        compose.runOnUiThread { container.onForeground() }
        compose.waitForIdle()
        assertTrue(posted().isEmpty())
        assertTrue(container.car.log.lines("default").isEmpty() && container.car.log.lines("willie").isEmpty())
    }

    // ---- when it does not work: said, never silent ----

    @Test fun aRefusedSendIsSaidAsAMessageAndTheHoldIsLetGo() {
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Frage?") }
        submitFails = true
        fire(replyIntent(posted().single(), "Antwort"))
        waitFor("failure message") { posted().singleOrNull()?.let { lines(it).last().second.startsWith("Das hat nicht geklappt") } == true }
        assertEquals("Kiro App", lines(posted().single()).last().first)
        assertEquals("Das hat nicht geklappt: Die Nachricht ist nicht angekommen.", lines(posted().single()).last().second)
        assertFalse("nothing to wait for", container.turns.holding.value)
    }

    @Test fun withoutAConnectionTheReplySaysSoInsteadOfDisappearing() {
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Frage?") }
        val n = posted().single()
        container.replyConnectMs = 400
        runCatching { server.shutdown() }
        socket!!.close(1001, "weg")
        waitFor("connection lost") { container.session.value!!.client.state.value !is app.kiro.protocol.ConnectionState.Connected }
        fire(replyIntent(n, "Hörst du mich?"))
        // the waiting time runs on the (paused) main looper's clock: move it past the shortened wait
        compose.runOnUiThread { shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2)) }
        waitFor("failure message") { posted().singleOrNull()?.let { lines(it).last().second.startsWith("Das hat nicht geklappt") } == true }
        assertTrue(lines(posted().single()).last().second, "Keine Verbindung" in lines(posted().single()).last().second)
        assertEquals(0, calls("prompt.submit").size)
        assertFalse(container.turns.holding.value)
    }

    @Test fun withPushSwitchedOffTheReplyGoesOutButTheCarIsToldTheAnswerWillNotCome() {
        container.settings.pushEnabled = false
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Frage?") }
        fire(replyIntent(posted().single(), "Antwort"))
        waitFor("prompt.submit") { calls("prompt.submit").isNotEmpty() }
        waitFor("notice") { posted().singleOrNull()?.let { lines(it).last().first == "Kiro App" } == true }
        assertTrue(lines(posted().single()).last().second, "Push-Nachrichten" in lines(posted().single()).last().second)
        assertFalse("nothing is held that nothing keeps alive", container.turns.holding.value)
    }

    @Test fun signedOutTheReplySaysSo() {
        // no sign-in: there is no session to send into
        compose.runOnUiThread { container.scope.launch { container.replyFromNotification("default", "local-1", "Hallo") } }
        waitFor("failure message") { posted().isNotEmpty() }
        assertTrue(lines(posted().single()).last().second, "nicht angemeldet" in lines(posted().single()).last().second)
    }

    @Test fun aLockedPhoneDoesNotSendAnythingThatSoundsLikeARestart() {
        signIn()
        away()
        compose.runOnUiThread { container.car.agentSaid("default", "local-1", "Frage?") }
        val n = posted().single()
        shadowOf(compose.activity.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        fire(replyIntent(n, "Starte das Gateway neu"))
        waitFor("refusal") { posted().singleOrNull()?.let { lines(it).last().second.contains("entsperrtem Handy") } == true }
        assertEquals(0, calls("prompt.submit").size)
        // an ordinary sentence still goes through while locked: that is what the car is for
        fire(replyIntent(posted().single(), "Wie wird das Wetter morgen"))
        waitFor("prompt.submit") { calls("prompt.submit").isNotEmpty() }
        assertTrue(calls("prompt.submit").single(), "\"text\":\"Wie wird das Wetter morgen\"" in calls("prompt.submit").single())
    }
}

private object Contacts3 { val all = listOf("default", "willie", "batman") }
