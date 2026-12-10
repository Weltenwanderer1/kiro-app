package app.kiro

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.kiro.media.MediaCache
import app.kiro.net.VpnGuardInterceptor
import app.kiro.protocol.GatewayHttp
import app.kiro.protocol.ServerUnreachableException
import app.kiro.protocol.VpnRequiredException
import app.kiro.protocol.isVpnRequired
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Sentinel findings for 0.1.1: no clear text without VPN, no half downloads served as finished files. */
@RunWith(AndroidJUnit4::class)
class SecurityFixesTest {
    private val server = MockWebServer()

    @Before fun setUp() = server.start()
    @After fun tearDown() = server.shutdown()

    @Test
    fun vpnOff_blocksClearTextBeforeAnythingIsSent() {
        val client = OkHttpClient.Builder().addInterceptor(VpnGuardInterceptor { false }).build()
        try {
            client.newCall(Request.Builder().url(server.url("/auth/password-login")).build()).execute()
            fail("expected VpnRequiredException")
        } catch (e: VpnRequiredException) {
            assertTrue(e.isVpnRequired())
        }
        assertEquals("nothing may reach the server", 0, server.requestCount)
    }

    @Test
    fun vpnOn_letsTheRequestThrough() {
        server.enqueue(MockResponse().setBody("ok"))
        val client = OkHttpClient.Builder().addInterceptor(VpnGuardInterceptor { true }).build()
        client.newCall(Request.Builder().url(server.url("/api/status")).build()).execute().use { assertEquals(200, it.code) }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun vpnOff_viaGatewayHttp_isReportedAsVpnRequired() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor(VpnGuardInterceptor { false }).build()
        try {
            GatewayHttp(server.url("/").toString(), client).isSignedIn()
            fail("expected ServerUnreachableException")
        } catch (e: ServerUnreachableException) {
            assertTrue(e.isVpnRequired())
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun truncatedDownload_isNotCachedAndLeavesNoPart() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val http = GatewayHttp(server.url("/").toString(), OkHttpClient())
        val cache = MediaCache(ctx) { http }
        cache.clear()
        // Server promises 1000 bytes and drops the connection after the first chunk.
        server.enqueue(
            MockResponse()
                .setBody("x".repeat(1000))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        try {
            cache.fetch("/home/user/out/bericht.pdf")
            fail("a truncated download must fail")
        } catch (e: Exception) {
            // expected: transport error or explicit length mismatch
        }
        assertNull(cache.cached("/home/user/out/bericht.pdf"))
        val leftovers = File(ctx.cacheDir, "media").walk().filter { it.isFile }.toList()
        assertTrue("no fragments left: $leftovers", leftovers.isEmpty())

        server.enqueue(MockResponse().setBody("vollständig"))
        val f = cache.fetch("/home/user/out/bericht.pdf")
        assertEquals("vollständig", f.readText())
        assertEquals(f, cache.cached("/home/user/out/bericht.pdf"))
    }

    @Test
    fun unknownProfileFromIntent_fallsBackToKiro() {
        Contacts.install(Contacts.LEGACY) // the list is process-wide; this test is about the three agents of an upgraded install
        assertEquals("default", Contacts.sanitize("root"))
        assertEquals("willie", Contacts.sanitize("willie"))
        assertNull(Contacts.sanitize(null))
    }
}
