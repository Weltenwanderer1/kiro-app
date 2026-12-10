package app.kiro.net

import app.kiro.i18n.Lang
import app.kiro.R
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.widget.Toast
import app.kiro.protocol.VpnRequiredException
import okhttp3.Interceptor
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
 * Plain HTTP is allowed only to the Tailscale address, and only because Tailscale encrypts that hop. Without an
 * active VPN the request would cross the open network in clear text, so it is refused before anything is
 * connected: no password, no session cookie, no WebSocket ticket leaves the phone. HTTPS is never blocked.
 *
 * Installed as application interceptor (runs before the cookie jar adds cookies) and as network interceptor
 * (re-checks every redirect hop).
 */
class VpnGuardInterceptor(private val vpn: VpnState) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        if (!url.isHttps && !vpn.isActive()) throw VpnRequiredException()
        return chain.proceed(chain.request())
    }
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
