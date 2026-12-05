package app.kiro.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Live probe of the push stream against the real ntfy server (Spec 0.3, "Fertig heißt"). READ ONLY: publishing to
 * the topic needs the server's token, which the app (and this probe) never has.
 *
 * Off by default: `KIRO_LIVE_PROBE=http://100.89.227.22:2586` (the ntfy base URL, reachable over Tailscale).
 * The report goes to the file named by `KIRO_LIVE_OUT` (default `build/live-push-probe.txt`).
 */
class PushLiveProbe {
    private val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    @Test fun `live server speaks the format the app parses`() {
        val base = System.getenv("KIRO_LIVE_PROBE")
        assumeTrue("set KIRO_LIVE_PROBE=<ntfy base url> to run", !base.isNullOrBlank())
        val out = StringBuilder()
        val http = base!!.trimEnd('/').toHttpUrl()
        val host = "${http.scheme}://${http.host}:9120" // the app derives the ntfy host from the gateway URL
        val port = http.port

        // 1. poll: whatever the 48 h cache holds parses as messages, nothing is "Ignored" by mistake
        val poll = get(NtfyEndpoint.url(host, port, null)!!.newBuilder().addQueryParameter("poll", "1").build().toString())
        assertEquals("poll status", 200, poll.first)
        val parsed = poll.second.lines().filter { it.isNotBlank() }.map { it to NtfyParser.parse(it) }
        out.appendLine("poll: ${parsed.size} line(s), ${parsed.count { it.second is NtfyLine.Message }} message(s)")
        assertTrue("every polled line is a message", parsed.all { it.second is NtfyLine.Message })
        val first = parsed.firstOrNull()?.second as? NtfyLine.Message

        // 2. since=<message id> and since=<unix time> are accepted
        if (first != null) {
            val r = get(NtfyEndpoint.url(host, port, first.message.id)!!.newBuilder().addQueryParameter("poll", "1").build().toString())
            assertEquals("since=<id>", 200, r.first)
            assertTrue("a message after its own id is not repeated", r.second.lines().none { it.contains("\"${first.message.id}\"") })
            out.appendLine("since=<id>: 200, ${r.second.lines().count { it.isNotBlank() }} newer line(s)")
        }
        val t = get(NtfyEndpoint.url(host, port, (System.currentTimeMillis() / 1000).toString())!!.newBuilder().addQueryParameter("poll", "1").build().toString())
        assertEquals("since=<unix time>", 200, t.first)
        out.appendLine("since=<unix time>: 200, ${t.second.lines().count { it.isNotBlank() }} line(s)")

        // 3. any other topic is closed
        val other = get("${http.scheme}://${http.host}:$port/other-topic/json?poll=1")
        assertEquals("other topics are 403", 403, other.first)
        out.appendLine("other topic: 403")

        // 4. the real stream class connects, sees `open` and ends cleanly on stop
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val state = MemoryPushState()
        val s = NtfyStream(client, { c -> NtfyEndpoint.url(host, port, c) }, state, scope, onMessage = { })
        runBlocking {
            s.start()
            withTimeout(15_000) { s.status.first { it == PushStatus.Connected } }
            out.appendLine("stream: Connected, cursor after open = ${state.cursor()}")
            assertTrue("the open event gives the first cursor", state.cursor()?.toLongOrNull() != null)
            s.stop()
            assertEquals(PushStatus.Off, s.status.value)
        }
        scope.cancel()

        val file = File(System.getenv("KIRO_LIVE_OUT") ?: "build/live-push-probe.txt")
        file.parentFile?.mkdirs()
        file.writeText(out.toString())
    }

    /** The app's own client (read timeout 90 s) holds the quiet stream across two keepalives (every 45 s) without a reconnect. */
    @Test fun `live stream stays connected across two keepalives`() {
        val base = System.getenv("KIRO_LIVE_PROBE")
        assumeTrue("set KIRO_LIVE_PROBE=<ntfy base url> to run", !base.isNullOrBlank())
        val http = base!!.trimEnd('/').toHttpUrl()
        val host = "${http.scheme}://${http.host}:9120"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seen = java.util.Collections.synchronizedList(mutableListOf<PushStatus>())
        val s = NtfyStream(PushController.defaultClient { true }, { c -> NtfyEndpoint.url(host, http.port, c) }, MemoryPushState(), scope, onMessage = { })
        val collector = scope.launch(Dispatchers.Unconfined) { s.status.collect { seen += it } }
        val started = System.currentTimeMillis()
        runBlocking {
            s.start()
            withTimeout(15_000) { s.status.first { it == PushStatus.Connected } }
            delay(100_000)
        }
        val held = (System.currentTimeMillis() - started) / 1000
        val still = s.status.value
        val trail = seen.toList() // before stop(), which adds Off
        s.stop()
        collector.cancel()
        scope.cancel()
        assertEquals("still connected after ${held}s", PushStatus.Connected, still)
        assertEquals("never left Connected: $trail", listOf(PushStatus.Off, PushStatus.Connecting, PushStatus.Connected), trail)
        File(System.getenv("KIRO_LIVE_OUT_HOLD") ?: "build/live-push-hold.txt").also { it.parentFile?.mkdirs() }
            .writeText("held ${held}s without leaving Connected: $trail\n")
    }

    private fun String.toHttpUrl() = okhttp3.HttpUrl.Builder().also { b ->
        val u = java.net.URI(this)
        b.scheme(u.scheme).host(u.host).port(if (u.port > 0) u.port else 80)
    }.build()

    private fun get(url: String): Pair<Int, String> =
        client.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.string() }
}
