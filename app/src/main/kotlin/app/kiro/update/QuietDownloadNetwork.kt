package app.kiro.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
import app.kiro.dist.DistHttp

/** An automatic APK transfer has one eligible route for its entire lifetime; manual transfers use the ordinary client. */
interface QuietDownloadNetwork {
    fun eligible(): Boolean
    fun bind(client: DistHttp): DistHttp
    fun watch(onLost: () -> Unit): AutoCloseable
}

class AndroidQuietDownloadNetwork private constructor(
    private val manager: ConnectivityManager,
    private val network: Network,
) : QuietDownloadNetwork {
    override fun eligible(): Boolean = runCatching {
        manager.activeNetwork == network && manager.getNetworkCapabilities(network)?.hasCapability(NET_CAPABILITY_NOT_METERED) == true
    }.getOrDefault(false)

    override fun bind(client: DistHttp): DistHttp = client.onNetwork(network, ::eligible)

    override fun watch(onLost: () -> Unit): AutoCloseable {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(current: Network) {
                if (current != network && !eligible()) onLost()
            }

            override fun onLost(lost: Network) {
                if (lost == network) onLost()
            }

            override fun onCapabilitiesChanged(current: Network, caps: NetworkCapabilities) {
                if (current == network && !caps.hasCapability(NET_CAPABILITY_NOT_METERED)) onLost()
            }
        }
        manager.registerDefaultNetworkCallback(callback)
        return AutoCloseable { runCatching { manager.unregisterNetworkCallback(callback) } }
    }

    companion object {
        fun current(context: Context): QuietDownloadNetwork? = runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = manager.activeNetwork ?: return null
            AndroidQuietDownloadNetwork(manager, network).takeIf { it.eligible() }
        }.getOrNull()
    }
}
