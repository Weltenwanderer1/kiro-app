package app.kiro.net

import app.kiro.protocol.CleartextRefusedException
import app.kiro.protocol.VpnRequiredException
import app.kiro.protocol.isCleartextRefused
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The clear-text rule as the app's HTTP clients enforce it (0.10): public addresses never get plain HTTP, private ones do, HTTPS is never blocked by it. */
class CleartextGuardTest {
    private val server = MockWebServer()
    @After fun stop() = runCatching { server.shutdown() }.let { }

    private fun client(vpn: Boolean = true) = OkHttpClient.Builder()
        .addNetworkGuards(VpnState { vpn })
        .connectTimeout(1, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build()

    private fun get(c: OkHttpClient, url: String) = c.newCall(Request.Builder().url(url).build()).execute().close()

    private fun refusedHost(url: String, c: OkHttpClient = client()): String? = try {
        get(c, url)
        null
    } catch (e: IOException) {
        (generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is CleartextRefusedException } as? CleartextRefusedException)?.host
    }

    @Test fun `plain http to a public ip is refused with the typed error`() {
        assertEquals("203.0.113.7", refusedHost("http://203.0.113.7:9120/"))
        assertEquals("8.8.8.8", refusedHost("http://8.8.8.8/"))
    }

    @Test fun `plain http to a host name is refused, whatever it looks like`() {
        assertEquals("example.org", refusedHost("http://example.org/"))
        assertEquals("my-server.my-tailnet.ts.net", refusedHost("http://my-server.my-tailnet.ts.net:9120/"))
        assertEquals("192.168.1.1.nip.io", refusedHost("http://192.168.1.1.nip.io/"))
    }

    @Test fun `plain http just outside the private ranges is refused`() {
        assertEquals("100.63.255.255", refusedHost("http://100.63.255.255/"))
        assertEquals("100.128.0.1", refusedHost("http://100.128.0.1/"))
        assertEquals("172.32.0.1", refusedHost("http://172.32.0.1/"))
    }

    @Test fun `the refused request never reaches any server`() {
        server.start()
        assertEquals("203.0.113.7", refusedHost("http://203.0.113.7:${server.port}/"))
        assertEquals(0, server.requestCount)
    }

    @Test fun `plain http to loopback and the home network passes the rule`() {
        server.enqueue(MockResponse().setBody("ok"))
        server.start()
        // 127.0.0.1 is the mock server: this one really connects.
        client(vpn = false).newCall(Request.Builder().url(server.url("/")).build()).execute().use { assertEquals(200, it.code) }
        // A private LAN address is not refused by the rule (it fails later, at connect time, because nobody is there).
        for (u in listOf("http://192.168.77.1:1/", "http://10.77.77.1:1/", "http://172.20.77.1:1/", "http://169.254.77.1:1/")) {
            assertEquals(u, null, refusedHost(u, client(vpn = false)))
        }
    }

    @Test fun `over tailscale plain http needs the vpn and is refused without it, before a connection`() {
        try {
            get(client(vpn = false), "http://100.64.0.1:9120/")
            fail("no VPN, no clear text over the Tailscale range")
        } catch (e: IOException) {
            assertTrue(e.toString(), generateSequence<Throwable>(e) { it.cause }.any { it is VpnRequiredException })
        }
        // With the VPN on, the rule lets it through (the connect then fails: nobody listens there).
        assertEquals(null, refusedHost("http://100.64.0.1:1/", client(vpn = true)))
    }

    @Test fun `https is never refused by the rule`() {
        // Nothing listens, so the call fails - but not because of the clear-text rule, and not for lack of a VPN.
        for (u in listOf("https://203.0.113.7:1/", "https://example.org.invalid/", "https://100.64.0.1:1/")) {
            try {
                get(client(vpn = false), u)
            } catch (e: IOException) {
                assertFalse(u, e.isCleartextRefused())
                assertFalse(u, generateSequence<Throwable>(e) { it.cause }.any { it is VpnRequiredException })
            }
        }
    }

    @Test fun `a redirect to plain http on a public name is refused on the redirect hop, before any request is sent`() {
        // The name resolves to this machine (the test's own DNS), so the connection exists and the network-level guard has to cut it.
        val other = MockWebServer().also { it.start() }
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://example.org:${other.port}/x"))
            server.start()
            val c = client(vpn = false).newBuilder().dns { listOf(java.net.InetAddress.getLoopbackAddress()) }.followRedirects(true).build()
            assertEquals("example.org", refusedHost(server.url("/").toString(), c))
            assertEquals("not a single request reached the redirect target", 0, other.requestCount)
        } finally {
            other.shutdown()
        }
    }

    @Test fun `the https-only client of the downloads refuses every plain http address, private ones too`() {
        server.start()
        val c = OkHttpClient.Builder().addInterceptor(HttpsOnlyInterceptor()).addNetworkInterceptor(HttpsOnlyInterceptor()).build()
        assertEquals("localhost", refusedHost(server.url("/").toString(), c))
        assertEquals("192.168.1.9", refusedHost("http://192.168.1.9/", c))
        assertEquals(0, server.requestCount)
    }
}
