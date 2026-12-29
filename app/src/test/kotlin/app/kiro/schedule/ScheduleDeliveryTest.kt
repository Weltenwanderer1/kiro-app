package app.kiro.schedule

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.kiro.AppContainer
import app.kiro.KiroApplication
import app.kiro.data.PersistentCookieJar
import app.kiro.data.SecureBox
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.util.Collections

/**
 * 0.9.4, the acceptance test of the main line: the REAL application (AppContainer, hub, queue, schedule, notifier) in the background,
 * as the alarm finds it, against a scripted gateway. A scheduled message that is due arrives exactly once in the session it was
 * planned for, however often the alarm, the safety net and the delivery worker ask; offline it waits and nothing is sent; deleted
 * nothing goes out; refused or signed out nothing is lost and a notification says so. What stays device-only: the alarm itself, Doze,
 * the boot broadcast and WorkManager's own scheduling (see the handoff of the card).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ScheduleDeliveryTest.App::class)
class ScheduleDeliveryTest {
    private object PlainBox : SecureBox {
        override fun seal(plain: String) = plain
        override fun open(blob: String): String? = blob
    }

    class SignedOutApp : App(signedIn = false)

    /** What the alarm finds: a process of its own, signed in (cookies), nothing on the screen. */
    open class App(private val signedIn: Boolean = true) : KiroApplication() {
        override fun newContainer() = AppContainer(this, box = PlainBox)

        override fun onCreate() {
            val cm = getSystemService(ConnectivityManager::class.java)
            val caps = ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
            shadowOf(this).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val url = server.url("/")
            getSharedPreferences("kiro_settings", Context.MODE_PRIVATE).edit()
                .putString("server_url", url.toString().trimEnd('/')).putBoolean("lock_enabled", false)
                .putBoolean("push_enabled", false).putBoolean("notification_permission_asked", true).commit()
            if (signedIn) {
                val jar = PersistentCookieJar(getSharedPreferences("kiro_session", Context.MODE_PRIVATE), PlainBox)
                val exp = System.currentTimeMillis() + 86_400_000
                jar.saveFromResponse(url, listOf(
                    Cookie.Builder().name("hermes_session_at").value("abc").hostOnlyDomain(server.hostName).path("/").expiresAt(exp).build(),
                    Cookie.Builder().name("hermes_session_rt").value("def").hostOnlyDomain(server.hostName).path("/").expiresAt(exp).build(),
                ))
            }
            super.onCreate()
        }
    }

    private class Recorder : ScheduleBackend {
        val armed = Collections.synchronizedList(mutableListOf<Long?>())
        @Volatile var deliveryRequests = 0
        override fun canScheduleExact() = true
        override fun arm(atMs: Long?) { armed += atMs }
        override fun requestDelivery() { deliveryRequests++ }
    }

    private val recorder = Recorder()
    private val container: AppContainer get() = (ApplicationProvider.getApplicationContext<Application>() as KiroApplication).container
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        rpc.clear(); submitError = null; gatewayUp = true
        sockets.clear()
        if (!started) { server.dispatcher = dispatcher(); server.start(); started = true }
    }

    @After fun tearDown() {
        runCatching { container.scope.cancel() }
        sockets.forEach { runCatching { it.cancel() } }
    }

    private fun boot(): AppContainer {
        val c = container
        c.scheduleBackend = recorder
        // The disk is read on IO threads: both lists are in before the alarm acts.
        waitFor("lists loaded") { c.scheduled.loaded.value && c.outbox.awaitLoaded(10) }
        return c
    }

    private fun submits() = synchronized(rpc) { rpc.filter { "\"method\":\"prompt.submit\"" in it } }
    private fun posted(): List<Notification> = shadowOf(ctx.getSystemService(NotificationManager::class.java)).allNotifications
    private fun texts(n: Notification) = listOf(n.extras.getCharSequence(Notification.EXTRA_TITLE), n.extras.getCharSequence(Notification.EXTRA_TEXT)).joinToString(" | ")

    /** Schedules for ~[inMs] ahead, then waits for that moment, so the message is really due (the app's clock is the real one). */
    private fun planned(c: AppContainer, text: String, session: String = "local-7", inMs: Long = 400): String {
        var id: String? = null
        c.scope.launch {
            val r = c.scheduler.schedule("default", session, text, emptyList(), System.currentTimeMillis() + inMs)
            id = (r as MessageScheduler.Result.Done).message.id
        }
        waitFor("planned") { id != null }
        Thread.sleep(inMs + 100)
        return id!!
    }

    /** What the alarm's receiver does: tick, from the main thread, wait for the answer. */
    private fun tick(c: AppContainer, waitMs: Long, deliver: Boolean = true): Boolean {
        var out: Boolean? = null
        c.scope.launch { out = c.scheduleTick(waitMs, deliver) }
        waitFor("tick finished", 40_000) { out != null }
        return out!!
    }

    private fun waitFor(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            // idleFor, not idle: Robolectric's main clock is fake, so a withTimeout on Main only fires when the test moves it on.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(25))
            if (System.currentTimeMillis() > end) throw AssertionError("timeout waiting for $what; rpc=${synchronized(rpc) { rpc.map { it.take(160) } }}")
            Thread.sleep(20)
        }
    }

    @Test fun dueMessageArrivesExactlyOnceInItsSessionAndIsSaidWithoutItsText() {
        val c = boot()
        val id = planned(c, "Geheimer Plan 4711")
        assertTrue("delivered", tick(c, waitMs = 20_000))

        val sent = submits()
        assertEquals("exactly one submit: $sent", 1, sent.size)
        assertTrue("planned session, not the one that happens to be open: ${sent[0]}", "\"session_id\":\"local-7\"" in sent[0])
        assertTrue("the planned id is the gateway's submission id: ${sent[0]}", id in sent[0])
        assertTrue(sent[0], "Geheimer Plan 4711" in sent[0])
        assertTrue("queue empty", c.outbox.items.value.isEmpty())
        assertTrue("list empty", c.scheduled.items.value.isEmpty())
        assertEquals("recorded as sent", listOf(id), c.scheduled.sent.value.map { it.id })
        assertFalse(c.scheduled.sent.value.single().late)
        assertNull("nothing planned any more: the alarm is off", recorder.armed.last())
        val notes = posted().map { texts(it) }
        assertTrue("one 'gesendet' notification: $notes", notes.any { "Geplante Nachricht an" in it && "gesendet" in it })
        assertTrue("never the message text on a notification: $notes", notes.none { "4711" in it })
    }

    @Test fun alarmSafetyNetAndDeliveryWorkerAtOnceStillSendOnce() {
        val c = boot()
        planned(c, "Nur einmal bitte")
        var done = 0
        // The receiver of the alarm, the sweep worker and the delivery worker all at the same time, twice.
        repeat(2) {
            c.scope.launch { c.scheduleTick(waitMs = 20_000); done++ }
            c.scope.launch { c.scheduleTick(waitMs = 20_000); done++ }
            c.scope.launch { c.deliverScheduled(waitMs = 20_000); done++ }
        }
        waitFor("all six finished", 40_000) { done == 6 }
        Thread.sleep(300); shadowOf(Looper.getMainLooper()).idle()
        assertEquals("exactly one submit: ${submits()}", 1, submits().size)
        assertTrue(c.outbox.items.value.isEmpty() && c.scheduled.items.value.isEmpty())
        assertEquals(1, c.scheduled.sent.value.size)
    }

    @Test fun offlineAtTheTimeItWaitsInTheQueueSendsNothingAndGoesOutWhenTheGatewayIsBack() {
        val c = boot()
        gatewayUp = false
        val id = planned(c, "Kommt später an")
        val finished = tick(c, waitMs = 1_500)
        assertFalse("not delivered: the caller (receiver) must hand over to the worker", finished)
        assertEquals("delivery worker requested", 1, recorder.deliveryRequests)
        assertTrue("nothing sent offline", submits().isEmpty())
        assertEquals("not lost: in the queue, marked as scheduled", listOf(id), c.outbox.items.value.map { it.id })
        assertTrue(c.outbox.items.value.single().scheduledForMs != null)
        assertTrue("it left the schedule only because it is safe in the queue", c.scheduled.items.value.isEmpty())
        assertTrue("and on disk", File(ctx.filesDir, "outbox.bin").length() > 0)

        // The delivery worker's turn, now with a gateway.
        gatewayUp = true
        var done: Boolean? = null
        c.scope.launch { done = c.deliverScheduled(waitMs = 30_000) }
        waitFor("worker finished", 40_000) { done != null }
        assertEquals(true, done)
        assertEquals("exactly one submit: ${submits()}", 1, submits().size)
        assertTrue(id in submits()[0])
        assertTrue(c.outbox.items.value.isEmpty())
        assertEquals(listOf(id), c.scheduled.sent.value.map { it.id })
    }

    @Test fun deletedBeforeItsTimeNothingGoesOutAndTheAlarmIsOff() {
        val c = boot()
        val id = planned(c, "Doch nicht", inMs = 600)
        c.scheduler.delete(id) // 600 ms: still ahead
        Thread.sleep(700)
        assertTrue(tick(c, waitMs = 3_000))
        assertTrue("nothing sent", submits().isEmpty())
        assertTrue(c.outbox.items.value.isEmpty() && c.scheduled.items.value.isEmpty())
        assertNull(recorder.armed.last())
        assertTrue(posted().none { "Geplante Nachricht" in texts(it) })
    }

    @Test fun refusedByTheServerNothingIsLostAndTheUserIsToldOnceWithoutTheText() {
        val c = boot()
        submitError = "Sitzung gesperrt"
        val id = planned(c, "Wird abgelehnt 9999")
        // The sign-in check runs in the background: while it is open the delivery answers "try again" at once, which is not what is tested.
        waitFor("sign-in decided") { c.auth.value !is app.kiro.AuthState.Checking }
        // A delivery worker can finish on an empty outbox. Move and verify the due item before starting it.
        assertTrue("due messages moved", tick(c, waitMs = 0, deliver = false))
        assertEquals(listOf(id), c.outbox.items.value.map { it.id })
        var done: Boolean? = null
        c.scope.launch { done = c.deliverScheduled(waitMs = 20_000) }
        waitFor("delivery finished", 40_000) { done != null }
        val m = c.outbox.items.value.single()
        assertEquals(id, m.id)
        assertTrue("keeps the server's reason: $m done=$done rpc=${synchronized(rpc) { rpc.map { it.take(200) } }}", m.error != null)
        assertEquals("one try, no storm", 1, submits().size)
        val notes = posted().map { texts(it) }
        assertTrue("stuck notification: $notes", notes.any { "nicht gesendet" in it })
        assertTrue("no text on the notification: $notes", notes.none { "9999" in it })
    }

    @Test @Config(application = SignedOutApp::class) fun signedOutTheMessageStaysAndIsSaid() {
        val c = boot()
        val id = planned(c, "Ohne Anmeldung 5555")
        var done: Boolean? = null
        c.scope.launch { done = c.scheduleTick(waitMs = 2_000) }
        waitFor("tick finished", 20_000) { done != null }
        assertTrue(submits().isEmpty())
        assertEquals(listOf(id), c.outbox.items.value.map { it.id })
        val notes = posted().map { texts(it) }
        assertTrue("says it is not signed in: $notes", notes.any { "nicht angemeldet" in it })
        assertTrue(notes.none { "5555" in it })
    }

    @Test fun theAlarmsReceiverIsWiredAndNeverThrowsIntoTheSystem() {
        val c = boot()
        planned(c, "Über den Receiver")
        val receiver = ScheduledReceiver()
        receiver.onReceive(ctx, Intent(AndroidScheduleBackend.ACTION_FIRE))
        waitFor("sent through the receiver", 30_000) { submits().size == 1 }
        // Garbage in: no crash.
        receiver.onReceive(ctx, null)
        receiver.onReceive(ctx, Intent("android.intent.action.BOOT_COMPLETED"))
        Thread.sleep(300); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, submits().size)
    }

    companion object {
        private val rpc = Collections.synchronizedList(mutableListOf<String>())
        private val sockets = Collections.synchronizedList(mutableListOf<WebSocket>())
        @Volatile private var submitError: String? = null
        @Volatile private var gatewayUp = true
        private var started = false
        val server = MockWebServer()

        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

        private fun session(id: String) = """{"session_id":"$id","stored_session_id":"$id","messages":[],"message_count":0,"running":false,
            "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub-$id","revision":1,"execution_generation":1,
            "pending":[],"prompts":[],"info":{"provider":"p","model":"m"}}"""

        private fun dispatcher() = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path!!.substringBefore('?')) {
                "/api/auth/me" -> if (gatewayUp) json("""{"user":"admin"}""") else MockResponse().setResponseCode(503)
                "/api/auth/ws-ticket" -> if (gatewayUp) json("""{"ticket":"tk","ttl_seconds":30}""") else MockResponse().setResponseCode(503)
                "/api/ws" -> if (!gatewayUp) MockResponse().setResponseCode(503) else MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        sockets += webSocket
                        webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
                        val method = Regex("\"method\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
                        rpc += text
                        val err = submitError
                        if (method == "prompt.submit" && err != null) {
                            webSocket.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"$err"}}""")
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
                        webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
                    }
                })
                else -> json("{}")
            }
        }
    }
}
