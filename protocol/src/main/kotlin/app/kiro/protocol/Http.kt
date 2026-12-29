package app.kiro.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The session is gone or the credentials are wrong: the user has to sign in again. */
class AuthException(val text: UiText, val rateLimited: Boolean = false) : Exception(text.debug()) {
    /** A text the server or a lower layer gave, shown as it is. */
    constructor(verbatimText: String, rateLimited: Boolean = false) : this(verbatim(verbatimText), rateLimited)
}

/** The server did not answer in a usable way (network, timeout, 5xx). Retrying later may help. */
class ServerUnreachableException(val text: UiText, cause: Throwable? = null) : Exception(text.debug(), cause) {
    constructor(verbatimText: String, cause: Throwable? = null) : this(verbatim(verbatimText), cause)
}

/**
 * Thrown by the app's transport guard when a plain-HTTP request would leave the phone without a VPN (Tailscale)
 * underneath: the request is refused before any connection, cookie or password is sent.
 */
class VpnRequiredException : IOException(MsgId.VPN_OFF.name.lowercase()) {
    companion object {
        /** What the user is told; the app puts it into words. */
        val TEXT: UiText = msg(MsgId.VPN_OFF)
    }
}

/** True if this failure (or a cause) is the VPN guard refusing the request, not a network problem. */
fun Throwable.isVpnRequired(): Boolean = generateSequence(this) { it.cause }.any { it is VpnRequiredException }

/**
 * What to tell the user about a failure: the typed text our own exceptions carry, a transport problem's own text, or [fallback].
 * Never builds a sentence itself.
 */
fun Throwable.uiText(fallback: UiText): UiText = when (this) {
    is AuthException -> text
    is ServerUnreachableException -> text
    is ConnectionLostException -> text
    is NotConnectedException -> text
    is VpnRequiredException -> VpnRequiredException.TEXT
    is CleartextRefusedException -> CleartextRefusedException.TEXT
    is HermesUpdateNotOffered -> text
    else -> message?.takeIf { it.isNotBlank() }?.let { verbatim(it) } ?: fallback
}

/** Status code and (when it is a JSON object) the body of a dashboard REST call. */
class RestReply(val code: Int, val body: JsonObject?)

class FileTransfer(val mime: String?, val length: Long, val stream: InputStream, private val response: Response) : AutoCloseable {
    override fun close() = response.close()
}

/**
 * REST side of the gateway Webapp listener: dashboard login (username/password), identity probe, the 30 s
 * single-use WebSocket ticket, file download. Authentication rides on the [OkHttpClient]'s cookie jar
 * (`hermes_session_at/_rt`, the gate refreshes the access cookie from the refresh cookie itself); tests may
 * add an interceptor instead.
 */
class GatewayHttp(val baseUrl: HttpUrl, val client: OkHttpClient) {
    constructor(baseUrl: String, client: OkHttpClient) : this(baseUrl.trimEnd('/').plus("/").toHttpUrl(), client)

    private val json = "application/json".toMediaType()

    fun url(path: String): HttpUrl = baseUrl.resolve(path.trimStart('/'))
        ?: throw IllegalArgumentException("bad path $path")

    /** `ws://host:port/api/ws` for an `http://` base (and `wss` for `https`). */
    fun wsUrl(): HttpUrl = url("api/ws")

    /** Signs in; the session cookies land in the client's cookie jar. Throws [AuthException] on bad credentials. */
    suspend fun login(username: String, password: String): Unit {
        val provider = passwordProvider()
        val body = buildJsonObject {
            put("provider", provider)
            put("username", username)
            put("password", password)
            put("next", "")
        }.toString().toRequestBody(json)
        exchange(Request.Builder().url(url("auth/password-login")).post(body).build()) { r ->
            when (r.code) {
                200 -> Unit
                401 -> throw AuthException(msg(MsgId.AUTH_BAD_CREDENTIALS))
                429 -> throw AuthException(msg(MsgId.AUTH_RATE_LIMITED), rateLimited = true)
                404 -> throw AuthException(msg(MsgId.AUTH_NO_PASSWORD_LOGIN))
                else -> throw ServerUnreachableException(msg(MsgId.LOGIN_FAILED_HTTP, r.code))
            }
        }
    }

    /** The first provider that accepts a password (the Webapp lists `basic`). */
    suspend fun passwordProvider(): String {
        val body = getJson("api/auth/providers")
        val list = body.arr("providers") ?: throw ServerUnreachableException(msg(MsgId.SERVER_NO_PROVIDERS))
        return list.mapNotNull { it as? JsonObject }
            .firstOrNull { it.bool("supports_password") == true }?.str("name")
            ?: throw AuthException(msg(MsgId.AUTH_NO_PASSWORD_PROVIDER))
    }

    /** Identity probe: true while the cookies/session are valid. */
    suspend fun isSignedIn(): Boolean = exchange(Request.Builder().url(url("api/auth/me")).get().build()) { r ->
        when {
            r.code == 200 -> true
            r.code == 401 || r.code == 403 -> false
            else -> throw ServerUnreachableException(msg(MsgId.SERVER_HTTP, r.code))
        }
    }

    suspend fun mintTicket(): String {
        val req = Request.Builder().url(url("api/auth/ws-ticket")).post("".toRequestBody(json)).build()
        return exchange(req) { r ->
            when (r.code) {
                200 -> {
                    val o = GatewayJson.parseToJsonElement(r.body.string()) as? JsonObject
                    o?.str("ticket") ?: throw ServerUnreachableException(msg(MsgId.TICKET_MISSING))
                }
                401, 403 -> throw AuthException(msg(MsgId.AUTH_EXPIRED))
                else -> throw ServerUnreachableException(msg(MsgId.TICKET_FAILED_HTTP, r.code))
            }
        }
    }

    /**
     * `POST /api/gateway/restart`: the dashboard's "restart the gateway, interrupting live turns" action. Only a 2xx counts;
     * the exact words of a refusal are never shown (they may carry server paths). Never called during development: the
     * route could be verified to exist only by calling it (see handoff).
     */
    suspend fun restartGateway() {
        val req = Request.Builder().url(url("api/gateway/restart")).post("".toRequestBody(json)).build()
        exchange(req) { r ->
            when {
                r.isSuccessful -> Unit
                r.code == 401 || r.code == 403 -> throw AuthException(msg(MsgId.AUTH_EXPIRED))
                r.code == 404 || r.code == 405 -> throw ServerUnreachableException(msg(MsgId.RESTART_NOT_OFFERED))
                else -> throw ServerUnreachableException(msg(MsgId.RESTART_REFUSED_HTTP, r.code))
            }
        }
    }

    /**
     * A dashboard REST call that answers JSON: the status code is the caller's to judge ([body] is null for anything that is
     * not a JSON object). Used by `/update` (`HttpHermesUpdate`), which must tell 404 from 5xx. [restGet] sends a GET and
     * nothing else; [restPost] exists for the one route that starts something.
     */
    suspend fun restGet(path: String): RestReply =
        exchange(Request.Builder().url(url(path)).get().build()) { r -> RestReply(r.code, parseObject(r.body.string())) }

    suspend fun restPost(path: String, jsonBody: String): RestReply =
        exchange(Request.Builder().url(url(path)).post(jsonBody.toRequestBody(json)).build()) { r -> RestReply(r.code, parseObject(r.body.string())) }

    /**
     * 0.12: a dashboard REST call with any [method] (GET, POST, PUT, DELETE), URL-encoded [query] values and an optional JSON
     * body (the admin pages: models and API keys). The body is only ever handed to OkHttp: it is not logged, not kept, and a
     * transport failure never quotes it. A 401/403 is the caller's to judge, like in [restGet].
     */
    suspend fun restCall(method: String, path: String, query: Map<String, String> = emptyMap(), jsonBody: String? = null): RestReply {
        val base = url(path).newBuilder()
        query.forEach { (k, v) -> base.addQueryParameter(k, v) }
        val body = if (method == "GET") null else (jsonBody ?: "").toRequestBody(json)
        return exchange(Request.Builder().url(base.build()).method(method, body).build()) { r -> RestReply(r.code, parseObject(r.body.string())) }
    }

    private val oauthClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .cache(null).callTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build()
    }

    /** Same authenticated origin, with no redirects, retries, disk cache, or parsing of error bodies. */
    internal suspend fun oauthCall(method: String, path: String, profile: String, jsonBody: String? = null): RestReply {
        val target = url("api/providers/oauth$path").newBuilder().addQueryParameter("profile", profile).build()
        val body = if (method == "GET") null else (jsonBody ?: "").toRequestBody(json)
        val request = Request.Builder().url(target).method(method, body).header("Cache-Control", "no-store").build()
        return exchange(request, oauthClient) { r ->
            val source = r.body.source()
            val parsed = if (!r.isSuccessful || source.request(256 * 1024L + 1)) null
                else parseOAuthObject(source.readUtf8())
            RestReply(r.code, parsed)
        }
    }

    private fun parseObject(text: String): JsonObject? = runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()

    suspend fun logout() {
        runCatching { exchange(Request.Builder().url(url("auth/logout")).post("".toRequestBody(json)).build()) { } }
    }

    /** `GET /api/fs/download?path=` – the way a `MEDIA:/path` line of the agent becomes bytes. */
    suspend fun download(path: String): FileTransfer = withContext(Dispatchers.IO) {
        val u = url("api/fs/download").newBuilder().addQueryParameter("path", path).build()
        val r = execute(Request.Builder().url(u).get().build())
        if (r.code == 401 || r.code == 403) {
            r.close()
            throw AuthException(msg(MsgId.AUTH_EXPIRED))
        }
        if (!r.isSuccessful) {
            val code = r.code
            r.close()
            throw ServerUnreachableException(if (code == 404) msg(MsgId.FILE_NOT_FOUND) else msg(MsgId.DOWNLOAD_FAILED_HTTP, code))
        }
        val body = r.body
        FileTransfer(body.contentType()?.toString(), body.contentLength(), body.byteStream(), r)
    }

    /**
     * `POST /api/audio/transcribe`: one utterance (WAV 16 kHz mono s16le) to text on our own server. Used only when the
     * phone has no on-device recognizer. Returns "" when the server heard no speech. The server needs about as long as
     * the recording lasts, so this call gets a longer read timeout than the rest.
     */
    suspend fun transcribe(wav: ByteArray): String = withContext(Dispatchers.IO) {
        val encoded = java.util.Base64.getEncoder().encodeToString(wav)
        val body = buildJsonObject { put("data_url", "data:audio/wav;base64,$encoded") }.toString().toRequestBody(json)
        val slow = client.newBuilder().readTimeout(150, java.util.concurrent.TimeUnit.SECONDS).build()
        exchange(Request.Builder().url(url("api/audio/transcribe")).post(body).build(), slow) { r ->
            when {
                r.code == 401 || r.code == 403 -> throw AuthException(msg(MsgId.AUTH_EXPIRED))
                !r.isSuccessful -> throw ServerUnreachableException(msg(MsgId.STT_FAILED_HTTP, r.code))
                else -> {
                    val o = GatewayJson.parseToJsonElement(r.body.string()) as? JsonObject
                        ?: throw ServerUnreachableException(msg(MsgId.STT_NOT_JSON))
                    o.str("transcript")?.trim().orEmpty()
                }
            }
        }
    }

    /**
     * The setup screen's "Test connection" (see [ServerCheck]). [username] and [password] may be empty: then only the first step
     * runs. Use a client with a cookie jar of its own: the test session is ended again and must never replace the real one.
     * Never throws except for cancellation.
     */
    suspend fun checkServer(username: String, password: String): ServerCheck {
        try {
            // 1. Is it Hermes? No login needed for this one.
            val providers = exchange(Request.Builder().url(url("api/auth/providers")).get().build()) { r -> r.code to r.body.string() }
            when {
                providers.first == 404 -> return if (statusLooksLikeHermes()) ServerCheck.TooOld else ServerCheck.NotHermes
                providers.first != 200 -> return ServerCheck.NotHermes
            }
            val list = (runCatching { GatewayJson.parseToJsonElement(providers.second) as? JsonObject }.getOrNull())?.arr("providers")
                ?: return ServerCheck.NotHermes
            val takesPassword = list.mapNotNull { it as? JsonObject }.any { it.bool("supports_password") == true }
            if (!takesPassword) return ServerCheck.NoPasswordLogin
            if (username.isBlank() || password.isEmpty()) return ServerCheck.FoundNoLogin
            // 2. The login, 3. the ticket of the WebSocket.
            login(username, password)
            val ticket = exchange(Request.Builder().url(url("api/auth/ws-ticket")).post("".toRequestBody(json)).build()) { r ->
                when {
                    r.code == 200 -> (runCatching { GatewayJson.parseToJsonElement(r.body.string()) as? JsonObject }.getOrNull())?.str("ticket") != null
                    r.code == 404 || r.code == 405 -> null
                    r.code == 401 || r.code == 403 -> throw AuthException(msg(MsgId.AUTH_EXPIRED))
                    else -> throw ServerUnreachableException(msg(MsgId.TICKET_FAILED_HTTP, r.code))
                }
            }
            logout()
            return when (ticket) {
                null -> ServerCheck.TooOld
                true -> ServerCheck.Ok
                false -> ServerCheck.Failed(msg(MsgId.TICKET_MISSING))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: AuthException) {
            return ServerCheck.BadLogin(e.text)
        } catch (e: ServerUnreachableException) {
            return when {
                e.isCleartextRefused() -> ServerCheck.Unreachable(CleartextRefusedException.TEXT, cleartextRefused = true)
                e.isVpnRequired() -> ServerCheck.Unreachable(VpnRequiredException.TEXT, vpnRequired = true)
                e.cause is IOException -> ServerCheck.Unreachable(e.text)
                else -> ServerCheck.Failed(e.text)
            }
        } catch (e: Exception) {
            return ServerCheck.Failed(msg(MsgId.NET_ERROR, e.javaClass.simpleName))
        }
    }

    /** A Hermes dashboard that predates the web app still answers `api/status` with a `version`. */
    private suspend fun statusLooksLikeHermes(): Boolean = try {
        exchange(Request.Builder().url(url("api/status")).get().build()) { r ->
            r.isSuccessful && (runCatching { GatewayJson.parseToJsonElement(r.body.string()) as? JsonObject }.getOrNull())?.str("version") != null
        }
    } catch (e: ServerUnreachableException) {
        false
    }

    private suspend fun getJson(path: String): JsonObject =
        exchange(Request.Builder().url(url(path)).get().build()) { r ->
            if (r.code == 401 || r.code == 403) throw AuthException(msg(MsgId.AUTH_EXPIRED))
            if (!r.isSuccessful) throw ServerUnreachableException(verbatim("HTTP ${r.code}"))
            GatewayJson.parseToJsonElement(r.body.string()) as? JsonObject
                ?: throw ServerUnreachableException(msg(MsgId.NOT_JSON))
        }

    /**
     * Sends [request] and hands the response to [block] — all on the IO dispatcher. Reading and even closing a
     * body touches the socket, so it must never happen on the caller's (often the main) thread; Android kills the
     * app with NetworkOnMainThreadException. Transport errors while reading become [ServerUnreachableException].
     */
    private suspend fun <T> exchange(request: Request, callClient: OkHttpClient = client, block: (Response) -> T): T = withContext(Dispatchers.IO) {
        val r = execute(request, callClient)
        try {
            r.use(block)
        } catch (e: IOException) {
            throw ServerUnreachableException(describe(e), e)
        }
    }

    /** Runs the call on OkHttp's dispatcher (non-blocking) and maps transport failures to a typed error. */
    private suspend fun execute(request: Request, callClient: OkHttpClient = client): Response = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            val call = callClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(ServerUnreachableException(describe(e), e))
                }

                override fun onResponse(call: Call, response: Response) {
                    cont.resume(response) { _, undelivered, _ -> undelivered.close() }
                }
            })
        }
    }

    private fun describe(e: IOException): UiText = when (e) {
        is VpnRequiredException -> VpnRequiredException.TEXT
        is CleartextRefusedException -> CleartextRefusedException.TEXT
        is java.net.SocketTimeoutException -> msg(MsgId.NET_TIMEOUT)
        is java.net.UnknownHostException -> msg(MsgId.NET_UNKNOWN_HOST)
        is java.net.ConnectException -> msg(MsgId.NET_REFUSED)
        else -> msg(MsgId.NET_ERROR, e.javaClass.simpleName)
    }
}
