package app.kiro.net

import app.kiro.i18n.Lang
import app.kiro.R
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.widget.Toast
import app.kiro.protocol.CleartextRefusedException
import app.kiro.protocol.HostAddress
import app.kiro.protocol.VpnRequiredException
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/** Is the active network a VPN (Tailscale)? */
fun interface VpnState {
    fun isActive(): Boolean
}

/** Reads the system's active network; false if there is none or it is not a VPN. */
class SystemVpnState(context: Context) : VpnState {
    private val cm = context.getSystemService(ConnectivityManager::class.java)

    override fun isActive(): Boolean {
        fun isVpn(n: android.net.Network?) = n != null && cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        if (isVpn(cm.activeNetwork)) return true
        // Split-tunnel VPNs like Tailscale (no exit node) are not always the default network; any up VPN counts.
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { isVpn(it) }
    }
}

/**
 * Clear text over the Tailscale range is allowed only because Tailscale encrypts that hop. Without an active VPN the request would
 * cross the open network in clear text, so it is refused before anything is connected: no password, no session cookie, no
 * WebSocket ticket leaves the phone. HTTPS is never blocked. [needsVpn] says which plain-HTTP addresses this applies to (all of
 * them by default; the app limits it to the Tailscale range, since a home network needs no VPN).
 *
 * Installed as application interceptor (runs before the cookie jar adds cookies) and as network interceptor
 * (re-checks every redirect hop).
 */
class VpnGuardInterceptor(
    private val vpn: VpnState,
    private val needsVpn: (HttpUrl) -> Boolean,
) : Interceptor {
    constructor(vpn: VpnState) : this(vpn, { true })

    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        if (!url.isHttps && needsVpn(url) && !vpn.isActive()) throw VpnRequiredException()
        return chain.proceed(chain.request())
    }
}

/**
 * The clear-text rule (0.10, see [HostAddress]): plain HTTP only to private addresses. Everything else is HTTPS. The Android
 * network security config cannot express IP ranges, so it lets clear text through and this interceptor decides, before any
 * connection is made. Installed on every OkHttp client of the app, as application and as network interceptor (every redirect
 * hop is checked too).
 */
class CleartextGuardInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        if (!url.isHttps && !HostAddress.clearTextAllowed(url.host)) throw CleartextRefusedException(url.host)
        return chain.proceed(chain.request())
    }
}

/**
 * For clients that talk to the public internet only (model downloads): no clear text at all, not even to a private address, on the
 * first request and on every redirect hop. Since 0.10 the platform no longer refuses clear text by itself, so this keeps what the
 * old network security config guaranteed for them.
 */
class HttpsOnlyInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        if (!url.isHttps) throw CleartextRefusedException(url.host)
        return chain.proceed(chain.request())
    }
}

/** Both guards, in the right order (clear-text rule first, then "VPN needed for the Tailscale range"), on application and network level. */
fun OkHttpClient.Builder.addNetworkGuards(vpn: VpnState): OkHttpClient.Builder {
    val needsVpn: (HttpUrl) -> Boolean = { HostAddress.vpnRequiredForClearText(it.host) }
    return addInterceptor(CleartextGuardInterceptor()).addInterceptor(VpnGuardInterceptor(vpn, needsVpn))
        .addNetworkInterceptor(CleartextGuardInterceptor()).addNetworkInterceptor(VpnGuardInterceptor(vpn, needsVpn))
}

object Tailscale {
    const val PACKAGE = "com.tailscale.ipn"

    /** Opens the Tailscale app; tells the user if it is not installed. */
    fun open(context: Context) {
        val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE)
        if (intent == null) {
            Toast.makeText(context, Lang.s(R.string.net_tailscale_missing), Toast.LENGTH_LONG).show()
            return
        }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
