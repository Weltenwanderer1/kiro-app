package app.kiro.dist

import app.kiro.protocol.isVpnRequired
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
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

/** A request to the static server failed; [message] is a short German sentence for the settings. */
class DistException(message: String, val vpnRequired: Boolean = false, cause: Throwable? = null) : Exception(message, cause)

/** The client for the static server: the app's own client (VPN guard, timeouts) but without the gateway's session cookies. */
fun OkHttpClient.forDist(): OkHttpClient = newBuilder().cookieJar(CookieJar.NO_COOKIES).build()

/**
 * GET with OkHttp's own dispatcher thread for the call and the IO dispatcher for reading, so nothing here ever touches a
 * socket on the main thread. Failures become [DistException]; cancelling the coroutine cancels the call.
 */
class DistHttp(private val client: OkHttpClient, private val io: CoroutineDispatcher = Dispatchers.IO) {
    /** A small text body (at most [maxBytes]); more than that is refused as "not what we asked for". */
    suspend fun text(url: HttpUrl, maxBytes: Long = 256 * 1024): String = open(url) { r ->
        val body = r.body
        val declared = body.contentLength()
        if (declared > maxBytes) throw DistException("Antwort des Servers ist zu groß")
        val bytes = body.source().use { src ->
            src.request(maxBytes + 1)
            if (src.buffer.size > maxBytes) throw DistException("Antwort des Servers ist zu groß")
            src.buffer.readByteArray()
        }
        String(bytes, Charsets.UTF_8)
    }

    /** Runs [block] on the IO dispatcher with the open 200-response; closes it afterwards. */
    suspend fun <T> open(url: HttpUrl, block: (Response) -> T): T = withContext(io) {
        val response = execute(Request.Builder().url(url).get().build())
        try {
            response.use {
                if (!it.isSuccessful) throw DistException(if (it.code == 404) "Auf dem Server liegt dazu nichts" else "Server antwortet mit HTTP ${it.code}")
                block(it)
            }
        } catch (e: DistException) {
            throw e
        } catch (e: IOException) {
            throw describe(e)
        }
    }

    private suspend fun execute(request: Request): Response = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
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
            e.isVpnRequired() -> DistException("Tailscale ist aus – bitte einschalten", vpnRequired = true, cause = e)
            e is java.net.SocketTimeoutException -> DistException("Server antwortet nicht (Zeitüberschreitung)", cause = e)
            e is java.net.UnknownHostException -> DistException("Server nicht gefunden", cause = e)
            e is java.net.ConnectException -> DistException("Verbindung abgelehnt – läuft Tailscale?", cause = e)
            else -> DistException("Verbindungsfehler", cause = e)
        }
    }
}
