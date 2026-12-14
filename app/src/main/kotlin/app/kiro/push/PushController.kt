package app.kiro.push

import app.kiro.i18n.Lang
import app.kiro.R
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import app.kiro.data.ServerScope
import app.kiro.net.NetworkWatcher
import app.kiro.net.addNetworkGuards
import app.kiro.net.VpnState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * The push stream of the app: the ntfy connection, the inbox/notification handling of what arrives, and the network
 * callbacks that make it reconnect at once. Started and stopped by [PushService]; nothing here touches the main thread.
 */
class PushController(
    context: Context,
    private val server: ServerScope,
    val state: PushState,
    inbox: Inbox,
    notifier: PushNotifier,
    vpn: VpnState,
    scope: CoroutineScope,
    /** The phone actions of the `kiro-act` topic (0.4). */
    actions: (NtfyMessage) -> Unit = {},
    client: OkHttpClient = defaultClient(vpn),
) {
    private val processor = PushProcessor(state, inbox, notifier, actions = actions, actionTopic = { server.pushActionTopic }, server = server.id)
    private val stream = NtfyStream(
        client = client,
        urlFor = { cursor ->
            NtfyEndpoint.streamUrl(server.serverUrl, server.ntfyUrl, server.pushPort, topicsOf(server), cursor)
        },
        state = state,
        scope = scope,
        onMessage = processor::handle,
    )
    private val network = PushNetwork(context, onSwitched = stream::reconnect, onAvailable = stream::nudge)

    val status: StateFlow<PushStatus> = stream.status

    @Volatile private var running = false

    @Synchronized
    fun start() {
        running = true
        stream.start()
        network.start()
    }

    @Synchronized
    fun stop() {
        running = false
        network.stop()
        stream.stop()
    }

    /** The port changed: drop the connection and connect to the new one (only if the stream is running at all). */
    @Synchronized
    fun restart() {
        if (!running) return
        stream.stop()
        stream.start()
    }

    companion object {
        /** The topics one server's stream reads: reports and phone actions, the ones that are set. */
        fun topicsOf(s: ServerScope): List<String> = listOf(s.pushTopic, s.pushActionTopic).filter { it.isNotEmpty() }.distinct()

        /** The same clear-text rules as the gateway client and no cookie jar: the topic is anonymous. */
        fun defaultClient(vpn: VpnState): OkHttpClient = OkHttpClient.Builder()
            .addNetworkGuards(vpn)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS) // the server's keepalive comes every 45 s
            .build()
    }
}

/**
 * Network callbacks of the stream: another default network (Wi-Fi <-> mobile) drops the socket and reconnects at
 * once, a network or VPN coming up (Tailscale switched on) only ends the waiting. Registration failures are ignored:
 * the backoff ladder still brings the stream back within a minute.
 */
class PushNetwork(
    context: Context,
    private val onSwitched: () -> Unit,
    private val onAvailable: () -> Unit,
) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private var defaultWatcher: NetworkWatcher? = null
    private val appContext = context.applicationContext
    private var registered = false

    // Split-tunnel VPNs (Tailscale) are often not the default network, so watch VPN networks on their own.
    private val anyNetwork = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onAvailable()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) onAvailable()
        }
    }

    @Synchronized
    fun start() {
        if (registered) return
        registered = true
        defaultWatcher = NetworkWatcher(appContext) { switched -> if (switched) onSwitched() else onAvailable() }.also { it.start() }
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(request, anyNetwork)
        }
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        registered = false
        defaultWatcher?.stop()
        defaultWatcher = null
        runCatching { cm.unregisterNetworkCallback(anyNetwork) }
    }
}

/** The words for a [PushStatus], used by the settings line and the permanent notification. */
object PushStatusText {
    fun notification(s: PushStatus): String = when (s) {
        PushStatus.Connected -> Lang.s(R.string.push_status_connected)
        PushStatus.Off, PushStatus.Connecting -> Lang.s(R.string.push_status_connecting)
        is PushStatus.Waiting -> Lang.s(R.string.push_status_waiting, s.reason)
        is PushStatus.Failed -> Lang.s(R.string.push_status_failed, s.code)
    }

    /** [lastMessage] is the already formatted time of the last message, or null. */
    fun settingsLine(s: PushStatus, enabled: Boolean, lastMessage: String?): String {
        val base = when {
            !enabled -> Lang.s(R.string.push_line_off)
            s == PushStatus.Connected -> Lang.s(R.string.push_line_connected)
            s == PushStatus.Off || s == PushStatus.Connecting -> Lang.s(R.string.push_line_connecting)
            s is PushStatus.Waiting -> Lang.s(R.string.push_line_waiting, s.reason)
            s is PushStatus.Failed -> Lang.s(R.string.push_line_failed, s.code)
            else -> "–"
        }
        return if (enabled && lastMessage != null) Lang.s(R.string.push_line_with_last, base, lastMessage) else base
    }
}
