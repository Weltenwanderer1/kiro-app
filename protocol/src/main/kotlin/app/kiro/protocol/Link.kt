package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class NotConnectedException(val text: UiText = msg(MsgId.NOT_CONNECTED)) : Exception(text.debug()) {
    constructor(verbatimText: String) : this(verbatim(verbatimText))
}

class ConnectionLostException(val text: UiText, cause: Throwable? = null) : Exception(text.debug(), cause) {
    constructor(verbatimText: String, cause: Throwable? = null) : this(verbatim(verbatimText), cause)
}

/** One live socket to the gateway, whatever carries it (OkHttp in production, a fake in tests). */
interface GatewayLink {
    /** Session/global events. Closes when the socket ends. */
    val events: ReceiveChannel<IncomingFrame.Event>

    /** Completes when the socket ended; the value says why (`null` = we closed it). */
    val closed: CompletableDeferred<Throwable?>

    suspend fun call(method: String, params: JsonObject, timeoutMs: Long = 30_000): JsonElement

    fun close()
}

fun interface LinkFactory {
    /** Opens a socket and finishes the handshake (`gateway.ready`, `client.capabilities`). */
    suspend fun open(): GatewayLink
}

/** [GatewayLink] over an OkHttp WebSocket. All frames are parsed on OkHttp's reader thread, never blocking it. */
class WsLink private constructor() : GatewayLink {
    private val ids = AtomicLong(0)
    private val waiting = ConcurrentHashMap<Long, CompletableDeferred<IncomingFrame.Response>>()
    private val channel = Channel<IncomingFrame.Event>(Channel.UNLIMITED)
    private val ready = CompletableDeferred<Unit>()
    private lateinit var socket: WebSocket

    override val events: ReceiveChannel<IncomingFrame.Event> get() = channel
    override val closed = CompletableDeferred<Throwable?>()

    override suspend fun call(method: String, params: JsonObject, timeoutMs: Long): JsonElement {
        if (closed.isCompleted) throw NotConnectedException()
        val id = ids.incrementAndGet()
        val slot = CompletableDeferred<IncomingFrame.Response>()
        waiting[id] = slot
        try {
            if (!socket.send(Frames.request(id, method, params))) throw ConnectionLostException(msg(MsgId.SEND_FAILED))
            val r = withTimeout(timeoutMs) { slot.await() }
            r.error?.let { throw it }
            return r.result ?: kotlinx.serialization.json.JsonNull
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw ConnectionLostException(msg(MsgId.NO_REPLY_TO, method), e)
        } finally {
            waiting.remove(id)
        }
    }

    override fun close() {
        if (::socket.isInitialized) socket.close(1000, "bye")
        finish(null)
    }

    private fun finish(reason: Throwable?) {
        if (!closed.complete(reason)) return
        val lost = ConnectionLostException(reason?.uiText(msg(MsgId.CONNECTION_ENDED)) ?: msg(MsgId.CONNECTION_ENDED), reason)
        waiting.values.forEach { it.completeExceptionally(lost) }
        waiting.clear()
        ready.completeExceptionally(lost)
        channel.close()
    }

    private val listener = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            when (val f = Frames.parse(text)) {
                is IncomingFrame.Response -> waiting.remove(f.id)?.complete(f)
                is IncomingFrame.Event -> {
                    if (f.type == "gateway.ready") ready.complete(Unit)
                    if (channel.trySend(f).isFailure) finish(ConnectionLostException(msg(MsgId.EVENT_BUFFER_FULL)))
                }
                is IncomingFrame.ServerRequest -> webSocket.send(Frames.methodNotFound(f.id))
                is IncomingFrame.Unparsed -> Unit
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
            finish(ConnectionLostException(msg(MsgId.SERVER_CLOSED, code)))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            finish(ConnectionLostException(msg(MsgId.CONNECTION_CLOSED, code)))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            finish(
                when (code) {
                    401, 403 -> AuthException(msg(MsgId.AUTH_EXPIRED))
                    else -> ConnectionLostException(verbatim(t.message ?: t.javaClass.simpleName), t)
                },
            )
        }
    }

    companion object {
        const val SUBPROTOCOL = "hermes-gateway-v1"
        const val TICKET_PREFIX = "hermes-gateway-ticket."

        /** Dials with a fresh ticket and finishes the handshake. */
        suspend fun open(http: GatewayHttp, readyTimeoutMs: Long = 10_000): WsLink {
            val ticket = http.mintTicket()
            val link = WsLink()
            val req = Request.Builder()
                .url(http.wsUrl())
                .header("Sec-WebSocket-Protocol", "$SUBPROTOCOL, $TICKET_PREFIX$ticket")
                .build()
            link.socket = http.client.newWebSocket(req, link.listener)
            try {
                withTimeout(readyTimeoutMs) { link.ready.await() }
                link.call(Rpc.Method.CAPABILITIES, Rpc.capabilities(), 10_000)
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                link.close()
                throw ConnectionLostException(msg(MsgId.SERVER_SILENT), e)
            } catch (e: CancellationException) {
                link.close()
                throw e
            } catch (e: Throwable) {
                @OptIn(ExperimentalCoroutinesApi::class)
                val reason = if (link.closed.isCompleted) link.closed.getCompleted() else null
                link.close()
                throw when {
                    reason is AuthException -> reason
                    e is AuthException -> e
                    else -> ConnectionLostException(e.uiText(msg(MsgId.CONNECT_FAILED)), e)
                }
            }
            return link
        }
    }
}
