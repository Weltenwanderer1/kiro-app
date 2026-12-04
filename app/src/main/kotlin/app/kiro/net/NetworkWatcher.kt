package app.kiro.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/** Tells the connection supervisor when the network changes (Wi-Fi <-> mobile data), so it reconnects at once. */
class NetworkWatcher(context: Context, private val onChange: (switched: Boolean) -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private var registered = false
    private var lastNetwork: Network? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // A different network than before: the old socket is dead even if it does not know yet.
            val switched = lastNetwork != null && lastNetwork != network
            lastNetwork = network
            onChange(switched)
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) onChange(false)
        }

        override fun onLost(network: Network) {
            if (lastNetwork == network) lastNetwork = null
        }
    }

    fun start() {
        if (registered) return
        runCatching { cm.registerDefaultNetworkCallback(callback); registered = true }
    }

    fun stop() {
        if (!registered) return
        runCatching { cm.unregisterNetworkCallback(callback) }
        registered = false
    }
}
