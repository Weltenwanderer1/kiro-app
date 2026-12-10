package app.kiro.protocol

import app.kiro.protocol.HostKind.LINK_LOCAL
import app.kiro.protocol.HostKind.LOOPBACK
import app.kiro.protocol.HostKind.NAME
import app.kiro.protocol.HostKind.PRIVATE_LAN
import app.kiro.protocol.HostKind.PUBLIC_IP
import app.kiro.protocol.HostKind.TAILSCALE
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The clear-text rule (0.10): HTTPS everywhere, plain HTTP only to private addresses. The classifier at its range borders. */
class HostAddressTest {
    private fun kind(h: String) = HostAddress.classify(h)

    @Test
    fun tailscaleRangeIsTheCgnatBlockAndNothingAroundIt() {
        assertEquals(PUBLIC_IP, kind("100.63.255.255"))
        assertEquals(TAILSCALE, kind("100.64.0.0"))
        assertEquals(TAILSCALE, kind("100.64.0.1"))
        assertEquals(TAILSCALE, kind("100.100.100.100"))
        assertEquals(TAILSCALE, kind("100.127.255.255"))
        assertEquals(PUBLIC_IP, kind("100.128.0.0"))
        assertEquals(PUBLIC_IP, kind("100.0.0.1"))
    }

    @Test
    fun rfc1918BlocksAndTheirBorders() {
        assertEquals(PRIVATE_LAN, kind("10.0.0.1"))
        assertEquals(PRIVATE_LAN, kind("10.255.255.255"))
        assertEquals(PUBLIC_IP, kind("9.255.255.255"))
        assertEquals(PUBLIC_IP, kind("11.0.0.0"))
        assertEquals(PUBLIC_IP, kind("172.15.255.255"))
        assertEquals(PRIVATE_LAN, kind("172.16.0.0"))
        assertEquals(PRIVATE_LAN, kind("172.31.255.255"))
        assertEquals(PUBLIC_IP, kind("172.32.0.0"))
        assertEquals(PUBLIC_IP, kind("192.167.1.1"))
        assertEquals(PRIVATE_LAN, kind("192.168.0.1"))
        assertEquals(PRIVATE_LAN, kind("192.168.255.255"))
        assertEquals(PUBLIC_IP, kind("192.169.0.1"))
    }

    @Test
    fun loopbackAndLinkLocal() {
        assertEquals(LOOPBACK, kind("127.0.0.1"))
        assertEquals(LOOPBACK, kind("127.255.255.254"))
        assertEquals(LOOPBACK, kind("localhost"))
        assertEquals(LOOPBACK, kind("LOCALHOST"))
        assertEquals(LOOPBACK, kind("::1"))
        assertEquals(LOOPBACK, kind("[::1]"))
        assertEquals(LINK_LOCAL, kind("169.254.0.1"))
        assertEquals(LINK_LOCAL, kind("169.254.255.255"))
        assertEquals(PUBLIC_IP, kind("169.253.0.1"))
        assertEquals(PUBLIC_IP, kind("169.255.0.1"))
        assertEquals(LINK_LOCAL, kind("fe80::1"))
        assertEquals(LINK_LOCAL, kind("febf::1"))
        assertEquals(PUBLIC_IP, kind("fec0::1"))
    }

    @Test
    fun ipv6PrivateAndTailscaleRanges() {
        assertEquals(TAILSCALE, kind("fd7a:115c:a1e0::1"))
        assertEquals(TAILSCALE, kind("fd7a:115c:a1e0:ab12:4843:cd96:6263:1234"))
        assertEquals(PRIVATE_LAN, kind("fd12:3456:789a::1"))
        assertEquals(PRIVATE_LAN, kind("fc00::1"))
        assertEquals(PUBLIC_IP, kind("2001:4860:4860::8888"))
        assertEquals(PUBLIC_IP, kind("2606:4700::1111"))
    }

    @Test
    fun anIpv4MappedAddressIsJudgedByItsIpv4Part() {
        assertEquals(PRIVATE_LAN, kind("::ffff:10.0.0.1"))
        assertEquals(TAILSCALE, kind("::ffff:100.64.0.1"))
        assertEquals(PUBLIC_IP, kind("::ffff:8.8.8.8"))
    }

    @Test
    fun hostNamesAreNeverPrivateNoMatterWhatTheyLookLike() {
        assertEquals(NAME, kind("example.org"))
        assertEquals(NAME, kind("my-server.my-tailnet.ts.net"))
        assertEquals(NAME, kind("10.0.0.1.example.org"))
        assertEquals(NAME, kind("192.168.1.1.nip.io"))
        assertEquals(NAME, kind("localhost.example.org"))
        assertEquals(NAME, kind(""))
    }

    @Test
    fun malformedAddressesAreNotIpAddresses() {
        assertEquals(NAME, kind("999.1.1.1"))
        assertEquals(NAME, kind("10.0.0"))
        assertEquals(NAME, kind("10.0.0.1.1"))
        assertEquals(NAME, kind("010.0.0.1"))
        assertEquals(NAME, kind("10.0.0.-1"))
        assertEquals(NAME, kind("+10.0.0.1"))
        assertEquals(NAME, kind("0x0a.0.0.1"))
        assertEquals(NAME, kind("a:b"))
        assertEquals(NAME, kind("fe80::zz"))
    }

    @Test
    fun clearTextIsAllowedOnlyToPrivateAddresses() {
        for (h in listOf("127.0.0.1", "localhost", "10.1.2.3", "172.20.0.5", "192.168.1.20", "169.254.1.1", "100.64.0.1", "fd7a:115c:a1e0::1", "::1")) {
            assertTrue("$h should allow clear text", HostAddress.clearTextAllowed(h))
        }
        for (h in listOf("8.8.8.8", "100.128.0.1", "172.32.0.1", "example.org", "my-server.my-tailnet.ts.net", "2001:4860::1", "")) {
            assertFalse("$h must not get clear text", HostAddress.clearTextAllowed(h))
        }
    }

    @Test
    fun onlyTheTailscaleRangeNeedsTheVpn() {
        assertTrue(HostAddress.vpnRequiredForClearText("100.64.0.1"))
        assertTrue(HostAddress.vpnRequiredForClearText("fd7a:115c:a1e0::1"))
        assertFalse(HostAddress.vpnRequiredForClearText("192.168.1.20"))
        assertFalse(HostAddress.vpnRequiredForClearText("127.0.0.1"))
        assertFalse(HostAddress.vpnRequiredForClearText("example.org"))
    }

    @Test
    fun classifyingNeverAsksDns() {
        // A name that would not resolve returns at once and is a plain name (no UnknownHostException, no lookup).
        val t0 = System.nanoTime()
        assertEquals(NAME, kind("this-host-does-not-exist.invalid"))
        assertTrue((System.nanoTime() - t0) < 2_000_000_000L)
    }

    @Test
    fun theTypedErrorIsFoundThroughItsCauses() {
        val e = java.io.IOException("wrapped", CleartextRefusedException("8.8.8.8"))
        assertTrue(e.isCleartextRefused())
        assertFalse(java.io.IOException("other").isCleartextRefused())
    }

    @Test
    fun loopbackServerIsReachableOverPlainHttpWithAnOrdinaryClient() {
        // Sanity: the classifier says "ok" for what the tests (and a home network) use.
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setBody("ok"))
            s.start()
            val u = s.url("/")
            assertTrue(HostAddress.clearTextAllowed(u.host))
            OkHttpClient().newCall(Request.Builder().url(u).build()).execute().use { assertEquals(200, it.code) }
        }
    }
}
