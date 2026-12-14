package app.kiro

import android.Manifest
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.kiro.actions.ActionFixtures
import app.kiro.data.PersistentCookieJar
import app.kiro.data.SecureBox
import app.kiro.protocol.ServerProfile
import app.kiro.protocol.ServerProfiles
import app.kiro.schedule.MessageScheduler
import app.kiro.schedule.ScheduleBackend
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Cookie
import okhttp3.HttpUrl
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

/**
 * 0.11, the acceptance test of "several Hermes servers": the REAL application (AppContainer, hub, queue, schedule, push, actions)
 * against TWO scripted gateways on the same host with different ports. Server 1 is "Alpha" (agents default + alpha), server 2 is "Beta"
 * (agents default + beta); each answers with its own conversations and sees only its own cookie.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = MultiServerTest.App::class)
class MultiServerTest {
    private object PlainBox : SecureBox {
        override fun seal(plain: String) = plain
        override fun open(blob: String): String? = blob
    }

    /** What the phone has: two servers, both signed in, server 1 active; each with its own cookie jar, agents and phone-action switch. */
    open class App : KiroApplication() {
        override fun newContainer() = AppContainer(this, box = PlainBox)

        override fun onCreate() {
            val cm = getSystemService(ConnectivityManager::class.java)
            val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
            shadowOf(this).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val e = getSharedPreferences("kiro_settings", Context.MODE_PRIVATE).edit()
                .putInt("settings_schema", 2).putBoolean("lock_enabled", false).putBoolean("notification_permission_asked", true)
                .putString("server_ids", "1,2").putString("active_server", "1").putInt("server_seq", 2)
                .putString("server_url", alpha.url("/").toString().trimEnd('/')).putString("username", "alex")
                .putString("server_label", "Alpha").putBoolean("push_enabled", false).putBoolean("agents_all", true)
                .putString("agents_cache", ServerProfiles.encode(listOf(ServerProfile("default", isDefault = true), ServerProfile("alpha"))))
                .putString("server_url@2", beta.url("/").toString().trimEnd('/')).putString("username@2", "bea")
                .putString("server_label@2", "Beta").putBoolean("push_enabled@2", false).putBoolean("agents_all@2", true)
                .putString("agents_cache@2", ServerProfiles.encode(listOf(ServerProfile("default", isDefault = true), ServerProfile("beta"))))
                .putBoolean("actions_enabled", false).putBoolean("actions_enabled@2", false)
            e.commit()
            saveLogin("kiro_session", alpha, "A")
            saveLogin("kiro_session-2", beta, "B")
            super.onCreate()
        }

        private fun saveLogin(prefs: String, server: MockWebServer, tag: String) {
            val jar = PersistentCookieJar(getSharedPreferences(prefs, Context.MODE_PRIVATE), PlainBox)
            val exp = System.currentTimeMillis() + 86_400_000
            jar.saveFromResponse(server.url("/"), listOf(
                Cookie.Builder().name("hermes_session_at").value("at-$tag").hostOnlyDomain(server.hostName).path("/").expiresAt(exp).build(),
                Cookie.Builder().name("hermes_session_rt").value("rt-$tag").hostOnlyDomain(server.hostName).path("/").expiresAt(exp).build(),
            ))
        }
    }

    private class Recorder : ScheduleBackend {
        val armed = Collections.synchronizedList(mutableListOf<Long?>())
        override fun canScheduleExact() = true
        override fun arm(atMs: Long?) { armed += atMs }
        override fun requestDelivery() {}
    }

    private val recorder = Recorder()
    private val container: AppContainer get() = (ApplicationProvider.getApplicationContext<Application>() as KiroApplication).container
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        Gateway.all.forEach { it.reset() }
    }

    @After fun tearDown() {
        runCatching { container.push.stop() }
        runCatching { container.scope.cancel() }
        Gateway.all.forEach { g -> g.sockets.forEach { runCatching { it.cancel() } } }
        Contacts.install(Contacts.LEGACY)
    }

    private fun boot(): AppContainer {
        val c = container
        c.scheduleBackend = recorder
        c.pushStarter = {}
        waitFor("lists loaded") { c.dataOf("1").scheduled.loaded.value && c.dataOf("1").outbox.awaitLoaded(10) }
        return c
    }

    private fun waitFor(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            // idleFor, not idle: Robolectric's main clock is fake, so a withTimeout on Main only fires when the test moves it on.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(25))
            if (System.currentTimeMillis() > end) throw AssertionError("timeout waiting for $what; alpha=${a.log()} beta=${b.log()}")
            Thread.sleep(20)
        }
    }

    private fun agents() = Contacts.all.map { it.profile }

    // ---- switching ----

    @Test fun twoServersSwitchBothWaysAndEachShowsItsOwnAgentsAndConversations() {
        val c = boot()
        c.onForeground()
        assertEquals("1", c.activeId)
        waitFor("alpha's conversation row") { c.session.value?.hub?.sessions("default")?.value?.rows?.any { it.title == "Gespräch Alpha" } == true }
        assertEquals(listOf("default", "alpha"), agents())

        assertTrue(c.switchServer("2"))
        assertEquals("2", c.activeId)
        assertEquals("the agents are the other server's at once (its cached list)", listOf("default", "beta"), agents())
        waitFor("beta's conversation row") { c.session.value?.hub?.sessions("default")?.value?.rows?.any { it.title == "Gespräch Beta" } == true }
        val rowsB = c.session.value!!.hub.sessions("default").value.rows.map { it.title }
        assertFalse("nothing of alpha on beta's list: $rowsB", rowsB.any { "Alpha" in it })
        assertEquals("2", c.session.value!!.serverId)

        assertTrue(c.switchServer("1"))
        assertEquals(listOf("default", "alpha"), agents())
        waitFor("alpha's row again") { c.session.value?.hub?.sessions("default")?.value?.rows?.any { it.title == "Gespräch Alpha" } == true }
        val rowsA = c.session.value!!.hub.sessions("default").value.rows.map { it.title }
        assertFalse("nothing of beta on alpha's list: $rowsA", rowsA.any { "Beta" in it })
        assertEquals("nothing is signed out by a switch", listOf(true, true), c.servers.value.map { it.signedIn })
        assertFalse("an unknown server is refused", c.switchServer("9"))
    }

    @Test fun onlyOneLiveSocketAtATimeAfterSwitching() {
        val c = boot()
        c.onForeground()
        waitFor("alpha's socket") { a.sockets.isNotEmpty() }
        c.switchServer("2")
        waitFor("beta's socket") { b.sockets.isNotEmpty() }
        waitFor("alpha's socket is closed") { a.closed >= 1 }
    }

    // ---- cookies ----

    @Test fun sameHostOtherPortEachKeepsItsOwnLoginAndNeverSendsItToTheOther() {
        val c = boot()
        c.onForeground()
        waitFor("alpha asked with its cookie") { a.cookieHeaders.isNotEmpty() }
        c.switchServer("2")
        waitFor("beta asked with its cookie") { b.cookieHeaders.isNotEmpty() }
        c.switchServer("1")
        waitFor("alpha again") { a.cookieHeaders.size >= 2 }
        assertEquals("same host", alpha.hostName, beta.hostName)
        assertNotEquals("different ports", alpha.port, beta.port)
        assertTrue("alpha got only its own cookies: ${a.cookieHeaders}", a.cookieHeaders.all { "at-A" in it && "-B" !in it })
        assertTrue("beta got only its own cookies: ${b.cookieHeaders}", b.cookieHeaders.all { "at-B" in it && "-A" !in it })
        // The jar of server 1 would match server 2's address (same host): the separation is the jars, not the host.
        val betaUrl: HttpUrl = beta.url("/api/auth/me")
        assertTrue(c.dataOf("1").cookieJar.loadForRequest(betaUrl).isNotEmpty())
        assertTrue(c.dataOf("2").cookieJar.loadForRequest(betaUrl).all { "B" in it.value })
    }

    // ---- scheduled messages ----

    @Test fun aScheduledMessageOfServerAGoesToAWhileBIsActive() {
        val c = boot()
        c.onForeground()
        c.switchServer("2")
        assertEquals("2", c.activeId)
        var id: String? = null
        c.scope.launch {
            val r = c.schedulerOf("1").schedule("default", "local-7", "Plan für Alpha 4711", emptyList(), System.currentTimeMillis() + 300)
            id = (r as MessageScheduler.Result.Done).message.id
        }
        waitFor("planned") { id != null }
        assertTrue("it is on alpha's list, not beta's", c.dataOf("1").scheduled.items.value.size == 1 && c.dataOf("2").scheduled.items.value.isEmpty())
        Thread.sleep(400)
        var done: Boolean? = null
        c.scope.launch { done = c.scheduleTick(waitMs = 20_000) }
        waitFor("tick finished", 40_000) { done != null }
        assertEquals(true, done)
        assertEquals("exactly one submit, at alpha: ${a.log()}", 1, a.submits().size)
        assertTrue(a.submits()[0], "local-7" in a.submits()[0] && id!! in a.submits()[0] && "Plan für Alpha 4711" in a.submits()[0])
        assertTrue("nothing went to beta: ${b.log()}", b.submits().isEmpty())
        assertEquals("beta stays the active server", "2", c.activeId)
        assertTrue(c.dataOf("1").outbox.items.value.isEmpty() && c.dataOf("1").scheduled.items.value.isEmpty())
        assertEquals(listOf(id), c.dataOf("1").scheduled.sent.value.map { it.id })
        assertTrue("the short connection is closed again", a.closed >= 1 || a.sockets.isEmpty())
    }

    @Test fun anUnsentMessageOfBStaysAtBWhenAIsActiveAndAIsUnreachableDoesNotLoseIt() {
        val c = boot()
        c.onForeground()
        var id: String? = null
        c.scope.launch {
            val r = c.schedulerOf("2").schedule("default", "local-8", "Für Beta", emptyList(), System.currentTimeMillis() + 300)
            id = (r as MessageScheduler.Result.Done).message.id
        }
        waitFor("planned") { id != null }
        Thread.sleep(400)
        b.up = false
        var done: Boolean? = null
        c.scope.launch { done = c.scheduleTick(waitMs = 1_500) }
        waitFor("tick finished", 40_000) { done != null }
        assertEquals("not delivered: the existing retry path applies", false, done)
        assertTrue(a.submits().isEmpty() && b.submits().isEmpty())
        assertEquals("safe in beta's queue", listOf(id), c.dataOf("2").outbox.items.value.map { it.id })
        assertTrue("and not in alpha's", c.dataOf("1").outbox.items.value.isEmpty())
        b.up = true
        done = null
        c.scope.launch { done = c.deliverScheduled(waitMs = 30_000) }
        waitFor("delivery finished", 40_000) { done != null }
        assertEquals("done=$done outbox=${c.dataOf("2").outbox.items.value} beta=${b.log()} cookies=${b.cookieHeaders.size}", 1, b.submits().size)
        assertTrue(a.submits().isEmpty())
    }

    // ---- phone actions ----

    private fun act(raw: String, server: String, id: String) {
        container.scope.launch { container.actions.handle(ActionFixtures.message(id, raw, time = System.currentTimeMillis() / 1000), server) }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
    }

    private fun timer() = ActionFixtures.make("timer", """{"seconds": 600, "label": "Nudeln"}""", id = "t", expires = System.currentTimeMillis() / 1000 + 300)

    @Test fun anActionFromAServerWithoutPermissionIsNotExecutedAndLeavesNoTrace() {
        val c = boot()
        c.onForeground()
        assertFalse(c.settings.server("2").actionsEnabled)
        act(timer(), "2", "n1")
        val app = ctx as Application
        assertEquals("nothing started", null, shadowOf(app).nextStartedActivity)
        assertTrue("no inbox entry, no notification", c.dataOf("2").inbox.items.value.isEmpty() && c.dataOf("1").inbox.items.value.isEmpty())
        assertTrue(shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test fun anActionFromAServerWithPermissionIsExecutedAndAnotherServersSwitchDoesNotCount() {
        val c = boot()
        c.onForeground()
        c.setPhoneActions("2", true)
        act(timer(), "1", "n-a") // alpha has no permission: dropped although beta has it
        assertEquals(null, shadowOf(ctx as Application).nextStartedActivity)
        act(timer(), "2", "n-b")
        val started = shadowOf(ctx as Application).nextStartedActivity
        assertEquals(android.provider.AlarmClock.ACTION_SET_TIMER, started?.action)
        assertEquals("the entry is in beta's inbox", 1, c.dataOf("2").inbox.items.value.size)
        assertTrue(c.dataOf("1").inbox.items.value.isEmpty())
        assertEquals("2", c.dataOf("2").inbox.items.value.single().server)
    }

    @Test fun theLedgerIsPerServerSoTheSameIdOfAnotherServerIsNotADuplicate() {
        val c = boot()
        c.onForeground()
        c.setPhoneActions("1", true); c.setPhoneActions("2", true)
        act(timer(), "1", "same-id")
        assertEquals(android.provider.AlarmClock.ACTION_SET_TIMER, shadowOf(ctx as Application).nextStartedActivity?.action)
        act(timer(), "2", "same-id")
        assertEquals("not seen as a duplicate of the other server's", android.provider.AlarmClock.ACTION_SET_TIMER, shadowOf(ctx as Application).nextStartedActivity?.action)
        act(timer(), "2", "same-id")
        assertEquals("but twice at the same server it is one", null, shadowOf(ctx as Application).nextStartedActivity)
    }

    // ---- push ----

    @Test fun everyServerWithPushOnGetsItsOwnStreamAndIdenticalOnesAreOpenedOnce() {
        val c = boot()
        c.settings.server("1").pushEnabled = true
        c.settings.server("2").pushEnabled = true
        c.settings.server("1").ntfyUrl = ntfy.url("/").toString().trimEnd('/'); c.settings.server("1").pushTopic = "t-one"; c.settings.server("1").pushActionTopic = "t-act"
        c.settings.server("2").ntfyUrl = ntfy.url("/").toString().trimEnd('/'); c.settings.server("2").pushTopic = "t-one"; c.settings.server("2").pushActionTopic = "t-act"
        c.push.start()
        assertEquals("identical URL and topics: one stream", listOf("1"), c.push.running())
        c.settings.server("2").pushTopic = "t-two"
        c.push.restart()
        assertEquals(listOf("1", "2"), c.push.running())
        c.settings.server("2").pushEnabled = false
        c.push.restart()
        assertEquals(listOf("1"), c.push.running())
    }

    // ---- removing ----

    @Test fun removingAServerDeletesItsDataAndLeavesTheOtherUntouched() {
        val c = boot()
        c.onForeground()
        c.settings.server("2").pushEnabled = true
        c.settings.server("2").ntfyUrl = ntfy.url("/").toString().trimEnd('/')
        c.settings.server("2").pushTopic = "only-beta"
        c.push.start()
        assertTrue("2" in c.push.running())
        var id: String? = null
        c.scope.launch { id = (c.schedulerOf("2").schedule("default", null, "Beta wartet", emptyList(), System.currentTimeMillis() + 3_600_000) as MessageScheduler.Result.Done).message.id }
        c.scope.launch { c.schedulerOf("1").schedule("default", null, "Alpha wartet", emptyList(), System.currentTimeMillis() + 3_600_000) }
        waitFor("both planned") { id != null && c.dataOf("1").scheduled.items.value.size == 1 }
        assertEquals(1, c.waitingFor("2"))
        c.dataOf("2").inbox.add(app.kiro.push.NtfyMessage("m-b", System.currentTimeMillis() / 1000, "Hallo", "Beta", 3))
        val sessionFile = File(ctx.applicationInfo.dataDir, "shared_prefs/kiro_session-2.xml")

        assertTrue(c.removeServer("2"))

        assertEquals(listOf("1"), c.settings.serverIds())
        assertFalse("its push stream is gone", "2" in c.push.running())
        assertTrue("its cookies are gone", c.dataOf("2").cookieJar.loadForRequest(beta.url("/")).isEmpty())
        assertTrue("its planned messages are gone", c.dataOf("2").scheduled.items.value.isEmpty() && c.dataOf("2").outbox.items.value.isEmpty())
        assertTrue("its inbox is gone", c.dataOf("2").inbox.items.value.isEmpty())
        assertTrue("its settings are gone", c.settings.server("2").serverUrl.isEmpty() && c.settings.server("2").label.isEmpty())
        assertFalse("its files are gone", File(ctx.filesDir, "scheduled-2.bin").exists() || File(ctx.filesDir, "outbox-2.bin").exists() || File(ctx.filesDir, "inbox-2.json").exists())
        assertTrue(!sessionFile.exists() || sessionFile.length() < 200)
        // The other server is untouched: login, planned message, settings, connection.
        assertEquals("1", c.activeId)
        assertTrue(c.dataOf("1").cookieJar.hasSession())
        assertEquals(1, c.dataOf("1").scheduled.items.value.size)
        assertEquals("Alpha", c.settings.server("1").label)
        assertEquals(AuthState.SignedIn, c.auth.value)
    }

    @Test fun removingTheActiveServerSwitchesToTheNextAndTheLastOneLeadsToTheSetup() {
        val c = boot()
        c.onForeground()
        assertTrue(c.removeServer("1"))
        assertEquals("2", c.activeId)
        assertEquals(AuthState.SignedIn, c.auth.value)
        assertEquals(listOf("default", "beta"), agents())
        assertEquals("the files of the first server (0.10 names) are free again", "", c.settings.server("1").serverUrl)
        assertTrue(c.removeServer("2"))
        assertEquals(emptyList<String>(), c.settings.serverIds())
        assertTrue(c.auth.value is AuthState.SignedOut)
        assertTrue("the setup screen starts empty", c.settings.serverUrl.isBlank())
    }

    // ---- notification tap ----

    @Test fun aTapOnANotificationOfTheOtherServerSwitchesToItAndOpensItsConversation() {
        val c = boot()
        assertEquals("1", c.activeId)
        val tap = MainActivity.intentFor(ctx, "beta", "2")
        val a = Robolectric.buildActivity(MainActivity::class.java, tap).create()
        assertEquals("2", c.activeId)
        assertEquals(listOf("default", "beta"), agents())
        assertEquals("beta", Contacts.sanitize(tap.getStringExtra(MainActivity.EXTRA_PROFILE)))
        a.destroy()

        c.switchServer("1")
        val inboxTap = MainActivity.inboxIntent(ctx, "m-1", "2")
        Robolectric.buildActivity(MainActivity::class.java, inboxTap).create().destroy()
        assertEquals("2", c.activeId)
    }

    @Test fun theLockScreenTextNeverNamesAServerOrAnAgent() {
        val c = boot()
        c.dataOf("2").inbox.add(app.kiro.push.NtfyMessage("m-priv", System.currentTimeMillis() / 1000, "Geheim", "Inhalt", 4))
        val item = c.dataOf("2").inbox.items.value.single()
        assertEquals("2", item.server)
        val n = app.kiro.push.NotificationFactory.message(ctx, item)
        val pub = n.publicVersion
        val shown = listOf(pub?.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE), pub?.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)).joinToString(" ")
        assertFalse(shown, "Beta" in shown || "Alpha" in shown || "beta" in shown)
    }

    // ---- the scripted gateways ----

    class Gateway(private val name: String, private val agents: List<String>, private val conversation: String, private val expectCookie: String) {
        val log = Collections.synchronizedList(mutableListOf<String>())
        val cookieHeaders = Collections.synchronizedList(mutableListOf<String>())
        val sockets = Collections.synchronizedList(mutableListOf<WebSocket>())
        @Volatile var up = true
        @Volatile var closed = 0

        fun reset() { log.clear(); cookieHeaders.clear(); sockets.forEach { runCatching { it.cancel() } }; sockets.clear(); up = true; closed = 0 }
        fun log(): List<String> = synchronized(log) { log.map { it.take(140) } }
        fun submits(): List<String> = synchronized(log) { log.filter { "\"method\":\"prompt.submit\"" in it } }

        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

        private fun session(id: String) = """{"session_id":"$id","stored_session_id":"$id","messages":[],"message_count":0,"running":false,
            "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub-$id","revision":1,"execution_generation":1,
            "pending":[],"prompts":[],"info":{"provider":"p","model":"m"}}"""

        fun dispatcher() = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.getHeader("Cookie")?.let { cookieHeaders += it }
                return when (request.path!!.substringBefore('?')) {
                    "/api/auth/me" -> if (up) json("""{"user":"admin"}""") else MockResponse().setResponseCode(503)
                    "/api/auth/ws-ticket" -> if (up) json("""{"ticket":"tk","ttl_seconds":30}""") else MockResponse().setResponseCode(503)
                    "/api/ws" -> if (!up) MockResponse().setResponseCode(503) else MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            sockets += webSocket
                            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed++ }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { closed++; webSocket.close(code, reason) }
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed++ }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
                            val method = Regex("\"method\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
                            log += text
                            val sid = Regex("\"session_id\":\"([^\"]+)\"").find(text)?.groupValues?.get(1) ?: "local-1"
                            val result = when (method) {
                                "client.capabilities" -> """{"server_requests":["approval","clarify"]}"""
                                "profiles.list" -> """{"profiles":[${agents.mapIndexed { i, n -> """{"name":"$n","is_default":${i == 0}}""" }.joinToString(",")}]}"""
                                "session.list" -> """{"sessions":[{"id":"local-9","session_id":"local-9","title":"$conversation","source":"gui","started_at":300.0,"last_active_at":300.0,"message_count":4,"running":false,"preview":"p","last_reply":"Antwort"}],"scope":"stored","next_cursor":null}"""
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

        companion object { val all = mutableListOf<Gateway>() }
        init { all += this }
    }

    companion object {
        // Both gateways run on the same host with different ports; a server starts by itself at its first `url()`.
        val a = Gateway("alpha", listOf("default", "alpha"), "Gespräch Alpha", "A")
        val b = Gateway("beta", listOf("default", "beta"), "Gespräch Beta", "B")
        val alpha = MockWebServer().also { it.dispatcher = a.dispatcher() }
        val beta = MockWebServer().also { it.dispatcher = b.dispatcher() }
        val ntfy = MockWebServer().also { it.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = MockResponse().setBody("") } }
    }
}
