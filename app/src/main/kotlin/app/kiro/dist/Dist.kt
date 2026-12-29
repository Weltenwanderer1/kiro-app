package app.kiro.dist

import android.net.Network
import app.kiro.i18n.Lang
import app.kiro.R
import app.kiro.protocol.isVpnRequired
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Where the small static server of the home machine lives (0.7): `latest.json` (updates), `heute.json` (the "Heute" card) and the
 * APKs. Same host as the gateway in the settings, port 8766, plain HTTP like the gateway (Tailscale encrypts the hop; the app's
 * [app.kiro.net.VpnGuardInterceptor] refuses it without a VPN and the network security config allows clear text to that host only).
 */
object DistEndpoint {
    const val PORT = 8766

    /** `http://<gateway host>:8766/`, or null when the server address in the settings is unusable. */
    fun base(serverUrl: String): HttpUrl? {
        val u = serverUrl.toHttpUrlOrNull() ?: return null
        if (u.host.isBlank()) return null
        return HttpUrl.Builder().scheme("http").host(u.host).port(PORT).build()
    }

    fun latest(base: HttpUrl): HttpUrl = base.resolve("latest.json")!!
    fun heute(base: HttpUrl): HttpUrl = base.resolve("heute.json")!!

    /** [name] must already have passed [app.kiro.update.UpdateParser]'s file-name check. */
    fun apk(base: HttpUrl, name: String): HttpUrl? = base.resolve(name)
}

/** A request to the static server failed; [message] is a short sentence for the settings, in the chosen language. */
class DistException(message: String, val vpnRequired: Boolean = false, cause: Throwable? = null) : Exception(message, cause)

/**
 * The client for the static server: the app's own client (VPN guard, timeouts) but without the gateway's session cookies and
 * without following redirects (the server never redirects; a redirect would only lead to somewhere that was not asked for).
 */
fun OkHttpClient.forDist(): OkHttpClient = newBuilder()
    .cookieJar(CookieJar.NO_COOKIES)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

/**
 * GET with OkHttp's own dispatcher thread for the call and the IO dispatcher for reading, so nothing here ever touches a
 * socket on the main thread. Failures become [DistException]; cancelling the coroutine cancels the call.
 */
class DistHttp(private val client: OkHttpClient, private val io: CoroutineDispatcher = Dispatchers.IO) {
    /** This client must never reuse a socket from, or fall back to, a different network. Keep the existing HTTP guards. */
    internal fun onNetwork(network: Network, eligible: () -> Boolean): DistHttp {
        // OkHttp lets the JVM open SOCKS sockets directly, without its SocketFactory. Fail closed on that route.
        if (client.proxy?.type() == Proxy.Type.SOCKS) throw IOException("unbound proxy")
        val selector = client.proxySelector
        return DistHttp(client.newBuilder().connectionPool(ConnectionPool())
            .socketFactory(network.socketFactory).dns { network.getAllByName(it).toList() }
            .proxySelector(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> = selector.select(uri).also { proxies ->
                    if (proxies.any { it.type() == Proxy.Type.SOCKS }) throw IOException("unbound proxy")
                }

                override fun connectFailed(uri: URI, address: SocketAddress, e: IOException) = selector.connectFailed(uri, address, e)
            })
            .addInterceptor { if (!eligible()) throw IOException("network changed"); it.proceed(it.request()) }
            .addNetworkInterceptor { if (!eligible()) throw IOException("network changed"); it.proceed(it.request()) }
            .build(), io)
    }

    /** A small text body (at most [maxBytes]); more than that is refused as "not what we asked for". */
    suspend fun text(url: HttpUrl, maxBytes: Long = 256 * 1024): String = open(url) { r ->
        val body = r.body
        val declared = body.contentLength()
        if (declared > maxBytes) throw DistException(Lang.s(R.string.dist_response_too_large))
        val bytes = body.source().use { src ->
            src.request(maxBytes + 1)
            if (src.buffer.size > maxBytes) throw DistException(Lang.s(R.string.dist_response_too_large))
            src.buffer.readByteArray()
        }
        String(bytes, Charsets.UTF_8)
    }

    /**
     * Runs [block] on the IO dispatcher with the open 200-response; closes it afterwards. [block] reads the body with blocking
     * calls, which a coroutine cancellation cannot interrupt by itself: so the call is bound to this coroutine and cancelled the
     * moment the coroutine is (the blocked read then fails at once and the transfer stops).
     */
    suspend fun <T> open(url: HttpUrl, block: (Response) -> T): T = withContext(io) {
        val call = client.newCall(Request.Builder().url(url).get().build())
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { runCatching { call.cancel() } } }
        try {
            val response = execute(call)
            try {
                response.use {
                    if (!it.isSuccessful) throw DistException(if (it.code == 404) Lang.s(R.string.dist_not_found) else Lang.s(R.string.dist_http_error, it.code))
                    block(it)
                }
            } catch (e: DistException) {
                throw e
            } catch (e: IOException) {
                throw describe(e)
            }
        } finally {
            watcher.cancel()
        }
    }

    private suspend fun execute(call: Call): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(describe(e))
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        })
    }

    companion object {
        fun describe(e: Throwable): DistException = when {
            e.isVpnRequired() -> DistException(Lang.s(R.string.dist_vpn_off), vpnRequired = true, cause = e)
            e is java.net.SocketTimeoutException -> DistException(Lang.s(R.string.dist_timeout), cause = e)
            e is java.net.UnknownHostException -> DistException(Lang.s(R.string.dist_unknown_host), cause = e)
            e is java.net.ConnectException -> DistException(Lang.s(R.string.dist_refused), cause = e)
            else -> DistException(Lang.s(R.string.dist_connection_error), cause = e)
        }
    }
}
