package app.kiro.protocol

import okhttp3.HttpUrl
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress

/** What kind of address a server host is, as far as plain HTTP is concerned. */
enum class HostKind {
    /** `127.0.0.0/8`, `::1`, `localhost`. */
    LOOPBACK,

    /** RFC 1918 (`10/8`, `172.16/12`, `192.168/16`) and IPv6 unique-local addresses (`fc00::/7`) other than Tailscale's. */
    PRIVATE_LAN,

    /** `169.254.0.0/16`, `fe80::/10`. */
    LINK_LOCAL,

    /** The Tailscale range: CGNAT `100.64.0.0/10` and Tailscale's IPv6 `fd7a:115c:a1e0::/48`. Only reachable through the VPN. */
    TAILSCALE,

    /** Any other IP address: the open internet. */
    PUBLIC_IP,

    /** A host *name* (`example.org`, `host.ts.net`): where it points is not known without asking DNS, so it counts as public. */
    NAME,
}

/**
 * The clear-text rule (0.10): HTTPS everywhere; plain HTTP only to private addresses. The Android network security config
 * cannot express IP ranges, so the app enforces this itself, on every request and every redirect hop
 * ([CleartextRefusedException], thrown by the app's interceptor).
 *
 * Nothing in here asks DNS: a host that is not an IP literal is a [HostKind.NAME] and never gets clear text.
 */
object HostAddress {
    fun classify(host: String): HostKind {
        val h = host.trim().trimStart('[').trimEnd(']').lowercase()
        if (h.isEmpty()) return HostKind.NAME
        if (h == "localhost") return HostKind.LOOPBACK
        val v4 = parseIPv4(h)
        if (v4 != null) return classifyV4(v4)
        if (':' in h) {
            // An IPv4-mapped address (::ffff:10.0.0.1) comes back as an Inet4Address: judge it like the IPv4 address it is.
            return when (val addr = ipv6Literal(h) ?: return HostKind.NAME) {
                is Inet4Address -> classifyV4(IntArray(4) { addr.address[it].toInt() and 0xff })
                else -> classifyV6(addr.address)
            }
        }
        return HostKind.NAME
    }

    /** Plain HTTP to this host is acceptable (loopback, home network, link-local, Tailscale). */
    fun clearTextAllowed(host: String): Boolean = when (classify(host)) {
        HostKind.PUBLIC_IP, HostKind.NAME -> false
        else -> true
    }

    /**
     * Clear text to this host is only acceptable with a VPN underneath (Tailscale encrypts that hop). A home network or loopback
     * needs none: nothing leaves the building.
     */
    fun vpnRequiredForClearText(host: String): Boolean = classify(host) == HostKind.TAILSCALE

    /** Strict dotted quad: exactly four decimal numbers 0..255, no sign, no leading zeros beyond a single "0". */
    internal fun parseIPv4(s: String): IntArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || p.any { it !in '0'..'9' }) return null
            if (p.length > 1 && p[0] == '0') return null
            val n = p.toInt()
            if (n > 255) return null
            out[i] = n
        }
        return out
    }

    private fun classifyV4(b: IntArray): HostKind = when {
        b[0] == 127 -> HostKind.LOOPBACK
        b[0] == 10 -> HostKind.PRIVATE_LAN
        b[0] == 172 && b[1] in 16..31 -> HostKind.PRIVATE_LAN
        b[0] == 192 && b[1] == 168 -> HostKind.PRIVATE_LAN
        b[0] == 169 && b[1] == 254 -> HostKind.LINK_LOCAL
        b[0] == 100 && b[1] in 64..127 -> HostKind.TAILSCALE
        else -> HostKind.PUBLIC_IP
    }

    private fun classifyV6(b: ByteArray): HostKind {
        fun u(i: Int) = b[i].toInt() and 0xff
        val allZeroButLast = (0 until 15).all { b[it].toInt() == 0 }
        return when {
            allZeroButLast && u(15) == 1 -> HostKind.LOOPBACK
            u(0) == 0xfe && (u(1) and 0xc0) == 0x80 -> HostKind.LINK_LOCAL
            // Tailscale: fd7a:115c:a1e0::/48
            u(0) == 0xfd && u(1) == 0x7a && u(2) == 0x11 && u(3) == 0x5c && u(4) == 0xa1 && u(5) == 0xe0 -> HostKind.TAILSCALE
            (u(0) and 0xfe) == 0xfc -> HostKind.PRIVATE_LAN
            else -> HostKind.PUBLIC_IP
        }
    }

    /** Only hex digits, colons and (for a mapped IPv4 tail) dots reach the resolver, so this never does a DNS lookup. */
    private fun ipv6Literal(h: String): InetAddress? {
        if (h.any { it !in '0'..'9' && it !in 'a'..'f' && it != ':' && it != '.' }) return null
        if (h.count { it == ':' } < 2) return null
        return try {
            InetAddress.getByName(h)
        } catch (e: Exception) {
            null
        }
    }

    /** The host of a URL as [classify] wants it. */
    fun classify(url: HttpUrl): HostKind = classify(url.host)
}

/**
 * Plain HTTP to an address outside the private ranges (or to a host *name*): refused before any connection is made, so no
 * password, cookie or ticket leaves the phone. HTTPS is never refused by this rule.
 */
class CleartextRefusedException(val host: String) : IOException(MsgId.CLEARTEXT_REFUSED.name.lowercase()) {
    companion object {
        val TEXT: UiText = msg(MsgId.CLEARTEXT_REFUSED)
    }
}

/** True if this failure (or a cause) is the clear-text rule refusing the request. */
fun Throwable.isCleartextRefused(): Boolean = generateSequence(this) { it.cause }.any { it is CleartextRefusedException }
