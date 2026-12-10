package app.kiro.push

import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith
import app.kiro.net.VpnGuardInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.TimeUnit

/** The stream against a scripted ntfy server: delivery, `since`, duplicates, backoff, no work on the main thread. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NtfyStreamTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val got = Collections.synchronizedList(mutableListOf<NtfyMessage>())
    private val threads = Collections.synchronizedList(mutableListOf<String>())

    @Before fun setUp() = server.start()

    @After fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private fun line(vararg parts: String) = parts.joinToString("\n", postfix = "\n")
    private fun open(time: Long = 1000) = """{"id":"open$time","time":$time,"event":"open","topic":"kiro"}"""
    private fun keepalive() = """{"id":"ka","time":1,"event":"keepalive","topic":"kiro"}"""
    private fun msg(id: String, text: String = "t-$id", time: Long = 1000) = """{"id":"$id","time":$time,"event":"message","topic":"kiro","message":"$text"}"""

    private fun stream(
        state: PushState = MemoryPushState(),
        backoff: PushBackoff = PushBackoff(listOf(30, 30, 30)),
        client: OkHttpClient = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build(),
        stableAfterMs: Long = 60_000,
        onMessage: (NtfyMessage) -> Unit = { got += it; threads += Thread.currentThread().name },
    ) = NtfyStream(
        client = client,
        urlFor = { cursor -> NtfyEndpoint.url("http://${server.hostName}:9120", server.port, cursor) },
        state = state, scope = scope, onMessage = onMessage, backoff = backoff, stableAfterMs = stableAfterMs,
    )

    private fun waitFor(what: String, ms: Long = 20_000, cond: () -> Boolean) = runBlocking {
        withTimeout(ms) { while (!cond()) delay(5) }
    }

    /**
     * A stream that stays open for [holdMs]: [lines] go out at once, a keepalive follows after the pause. The client
     * only sees the end of a fixed-length body after the last byte, so it is "connected and quiet" in between, like
     * the real server (whose stream has no end at all).
     */
    private fun heldOpen(vararg lines: String, holdMs: Long = 3000): MockResponse {
        val first = line(*lines)
        return MockResponse().setBody(first + line(keepalive())).throttleBody(first.length.toLong(), holdMs, TimeUnit.MILLISECONDS)
    }

    private fun sinceOf(i: Int): String? = server.takeRequest(20, TimeUnit.SECONDS)!!.requestUrl!!.queryParameter("since")

    @Test fun `messages arrive in order, keepalive, broken lines and unknown events are skipped`() {
        server.enqueue(MockResponse().setBody(line(open(), keepalive(), msg("a"), "{kaputt", msg("b"), """{"id":"p","event":"poll_request"}""", "", msg("c"))))
        val s = stream()
        s.start()
        waitFor("3 messages") { got.size >= 3 }
        s.stop()
        assertEquals(listOf("a", "b", "c"), got.take(3).map { it.id })
        assertEquals("t-b", got[1].message)
    }

    @Test fun `first connection has no since, a reconnect continues after the last message id`() {
        val state = MemoryPushState()
        server.enqueue(MockResponse().setBody(line(open(1796454285), msg("a"), msg("b"))))
        server.enqueue(MockResponse().setBody(line(open(), msg("c"))))
        val s = stream(state, onMessage = { got += it; state.markSeen(it, 1) })
        s.start()
        waitFor("3 messages") { got.size >= 3 }
        s.stop()
        assertNull("first request: now, not history", sinceOf(1))
        assertEquals("second request: after b", "b", sinceOf(2))
        assertEquals(listOf("a", "b", "c"), got.take(3).map { it.id })
    }

    @Test fun `without any message the first server time is the cursor, so nothing is lost in a gap`() {
        val state = MemoryPushState()
        server.enqueue(MockResponse().setBody(line(open(1796454285), keepalive())))
        server.enqueue(MockResponse().setBody(line(open(1796454300))))
        val s = stream(state)
        s.start()
        waitFor("two requests") { server.requestCount >= 2 }
        s.stop()
        assertNull(sinceOf(1))
        assertEquals("1796454285", sinceOf(2))
    }

    @Test fun `a restart continues from the stored cursor`() {
        val state = MemoryPushState()
        state.markSeen(NtfyMessage("persisted", 5, null, "x"), 1)
        server.enqueue(MockResponse().setBody(line(open(), msg("after"))))
        val s = stream(state)
        s.start()
        waitFor("message") { got.isNotEmpty() }
        s.stop()
        assertEquals("persisted", sinceOf(1))
    }

    @Test fun `duplicates of a replay are handled once`() {
        val state = MemoryPushState()
        val handled = Collections.synchronizedList(mutableListOf<String>())
        val processor = PushProcessor(state, Inbox(InboxStorage { }, writer = { it.run() }).also { it.load(emptyList()) }, object : PushNotifier {
            override fun message(item: InboxItem) { handled += item.id }
            override fun turnDone(profile: String, done: TurnDone) = Unit
            override fun needsYou(profile: String) = Unit
        })
        server.enqueue(MockResponse().setBody(line(open(), msg("a"), msg("a"), msg("b"))))
        server.enqueue(MockResponse().setBody(line(open(), msg("b"), msg("c"))))
        val s = stream(state, onMessage = processor::handle)
        s.start()
        waitFor("c handled") { "c" in handled }
        s.stop()
        assertEquals(listOf("a", "b", "c"), handled.toList())
    }

    @Test fun `an exception in the message handler does not end the stream`() {
        var calls = 0
        server.enqueue(MockResponse().setBody(line(open(), msg("a"), msg("b"))))
        val s = stream(onMessage = { calls++; if (it.id == "a") error("boom") else got += it })
        s.start()
        waitFor("b delivered") { got.any { it.id == "b" } }
        s.stop()
        assertEquals(2, calls)
    }

    @Test fun `all network work runs off the calling thread`() {
        server.enqueue(MockResponse().setBody(line(open(), msg("a"))))
        val s = stream()
        val caller = Thread.currentThread().name
        s.start()
        waitFor("message") { got.isNotEmpty() }
        s.stop()
        assertFalse(threads.any { it == caller })
        assertTrue(threads.all { it.startsWith("DefaultDispatcher") || it.contains("OkHttp") })
    }

    @Test fun `status goes connecting then connected, off after stop`() = runBlocking {
        server.enqueue(heldOpen(open()))
        val s = stream()
        assertEquals(PushStatus.Off, s.status.value)
        s.start()
        withTimeout(20_000) { s.status.first { it == PushStatus.Connected } }
        s.stop()
        assertEquals(PushStatus.Off, s.status.value)
        delay(100)
        assertEquals("a stopped stream stays off", PushStatus.Off, s.status.value)
    }

    @Test fun `stop ends the requests`() {
        server.enqueue(MockResponse().setBody(line(open())))
        val s = stream(backoff = PushBackoff(listOf(20)))
        s.start()
        waitFor("a first request") { server.requestCount >= 1 }
        s.stop()
        Thread.sleep(100)
        val n = server.requestCount
        Thread.sleep(300)
        assertEquals(n, server.requestCount)
    }

    @Test fun `http 403 is a quiet failure that retries on the ladder, a good answer recovers`() = runBlocking {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(403).setBody("forbidden")) }
        server.enqueue(heldOpen(open()))
        val seen = Collections.synchronizedList(mutableListOf<PushStatus>())
        val s = stream(backoff = PushBackoff(listOf(100, 200, 400)))
        val collector = scope.launch(Dispatchers.Unconfined) { s.status.collect { seen += it } }
        s.start()
        withTimeout(20_000) { s.status.first { it == PushStatus.Connected } }
        s.stop()
        collector.cancel()
        val failed = seen.filterIsInstance<PushStatus.Failed>()
        assertEquals(listOf(403, 403, 403), failed.map { it.code })
        assertEquals("ladder 100 -> 200 -> 400", listOf(100L, 200L, 400L), failed.map { it.retryInMs })
    }

    @Test fun `the ladder starts again after a connection that held long enough`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(500))
        val first = line(open())
        // open line at once, the rest 200 ms later: the connection is "stable" (> 80 ms) before it ends
        server.enqueue(MockResponse().setBody(first + line(keepalive())).throttleBody(first.length.toLong(), 200, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setResponseCode(500))
        val seen = Collections.synchronizedList(mutableListOf<PushStatus>())
        val s = stream(backoff = PushBackoff(listOf(100, 200, 400, 800)), stableAfterMs = 80)
        val collector = scope.launch(Dispatchers.Unconfined) { s.status.collect { seen += it } }
        s.start()
        waitFor("4 requests") { server.requestCount >= 4 }
        withTimeout(20_000) { while (seen.count { it is PushStatus.Failed } < 3) delay(10) }
        s.stop()
        collector.cancel()
        val waits = seen.mapNotNull {
            when (it) {
                is PushStatus.Failed -> it.retryInMs
                is PushStatus.Waiting -> it.retryInMs
                else -> null
            }
        }
        // 500 -> 100, 500 -> 200, stable stream ended -> back to 100, 500 -> 200 (not 800)
        assertEquals(listOf(100L, 200L, 100L, 200L), waits.take(4))
    }

    @Test fun `no tailscale means quiet waiting without a single request`() = runBlocking {
        val noVpn = OkHttpClient.Builder().addInterceptor(VpnGuardInterceptor { false }).addNetworkInterceptor(VpnGuardInterceptor { false }).build()
        val s = stream(client = noVpn, backoff = PushBackoff(listOf(100)))
        s.start()
        val w = withTimeout(20_000) { s.status.first { it is PushStatus.Waiting } } as PushStatus.Waiting
        s.stop()
        assertEquals("Tailscale ist aus", w.reason)
        assertEquals(0, server.requestCount)
    }

    @Test fun `a dead connection ends in waiting, not in a crash, and the stream comes back`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(MockResponse().setBody(line(open(), msg("a"))))
        val s = stream()
        s.start()
        waitFor("a delivered after the drop") { got.any { it.id == "a" } }
        s.stop()
    }

    @Test fun `nudge skips the wait`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(heldOpen(open()))
        val s = stream(backoff = PushBackoff(listOf(60_000)))
        s.start()
        withTimeout(20_000) { s.status.first { it is PushStatus.Failed } }
        s.nudge()
        withTimeout(20_000) { s.status.first { it == PushStatus.Connected } }
        s.stop()
        assertEquals(2, server.requestCount)
    }

    @Test fun `reconnect drops a live connection and connects again at once`() = runBlocking {
        server.enqueue(MockResponse().setBody(line(open())).setBodyDelay(8, TimeUnit.SECONDS)) // held open (body never arrives in time)
        server.enqueue(MockResponse().setBody(line(open(), msg("again"))))
        val s = stream(backoff = PushBackoff(listOf(60_000)))
        s.start()
        waitFor("first request") { server.requestCount >= 1 }
        Thread.sleep(100)
        s.reconnect()
        waitFor("delivery on the new connection") { got.any { it.id == "again" } }
        s.stop()
        assertEquals(2, server.requestCount)
    }
}
