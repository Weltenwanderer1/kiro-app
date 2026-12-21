package app.kiro.protocol

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.atomic.AtomicBoolean

/** What the gateway's speech socket (`/api/audio/speak-stream`) sends back. */
sealed interface SpeakEvent {
    /** Audio format of the PCM frames that follow: signed 16 bit little endian. */
    data class Start(val sampleRate: Int, val channels: Int) : SpeakEvent

    /** One PCM frame (the server sends one per sentence). */
    class Audio(val pcm: ByteArray) : SpeakEvent

    /** Everything was spoken; the socket is done. */
    data object End : SpeakEvent

    /** The server synthesised nothing (provider trouble): nothing will be heard for this reply. */
    data object Fallback : SpeakEvent

    /** The socket broke or was refused before [End]. [error] is [AuthException], [ConnectionLostException], … */
    data class Failed(val error: Throwable) : SpeakEvent
}

/** One speech session = one reply: feed text, close the text, listen. */
interface SpeakConnection {
    /** Closes after [SpeakEvent.End], [SpeakEvent.Fallback] or [SpeakEvent.Failed] (and silently after [stop]). */
    val events: ReceiveChannel<SpeakEvent>

    /** Text delta of the reply being generated. Returns false if the socket is gone. */
    fun sendText(text: String): Boolean

    /** The reply is complete; the server speaks what is left and answers with [SpeakEvent.End]. */
    fun done(): Boolean

    /** Barge-in: abort the speech at once and close. */
    fun stop()

    /** Closes without a goodbye frame (the owner is going away). */
    fun close()
}

fun interface SpeakConnector {
    suspend fun open(): SpeakConnection
}

/** [SpeakConnection] over an OkHttp WebSocket; every callback is parsed defensively (nothing may escape to OkHttp's thread). */
class WsSpeakConnection private constructor() : SpeakConnection {
    private val channel = Channel<SpeakEvent>(Channel.UNLIMITED)
    private val finished = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private lateinit var socket: WebSocket

    override val events: ReceiveChannel<SpeakEvent> get() = channel

    override fun sendText(text: String): Boolean = send(frame("text", text))

    override fun done(): Boolean = send(buildJsonObject { put("done", true) }.toString())

    override fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        runCatching { if (::socket.isInitialized) socket.send(buildJsonObject { put("stop", true) }.toString()) }
        finish(null)
        runCatching { if (::socket.isInitialized) socket.close(1000, "stop") }
    }

    override fun close() {
        stopped.set(true)
        finish(null)
        runCatching { if (::socket.isInitialized) socket.close(1000, "bye") }
    }

    private fun send(frame: String): Boolean =
        !stopped.get() && !finished.get() && runCatching { socket.send(frame) }.getOrDefault(false)

    private fun frame(key: String, value: String) = buildJsonObject { put(key, value) }.toString()

    /** Ends the event stream once. [reason] != null reports a failure unless the user stopped it. */
    private fun finish(reason: SpeakEvent?) {
        if (!finished.compareAndSet(false, true)) return
        if (reason != null && !stopped.get()) channel.trySend(reason)
        channel.close()
    }

    private val listener = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            try {
                val o = GatewayJson.parseToJsonElement(text) as? JsonObject ?: return
                when (o.str("type")) {
                    "start" -> channel.trySend(SpeakEvent.Start(o.long("sample_rate")?.toInt() ?: 24_000, o.long("channels")?.toInt() ?: 1))
                    "end" -> { channel.trySend(SpeakEvent.End); finish(null) }
                    "fallback" -> { channel.trySend(SpeakEvent.Fallback); finish(null) }
                    "error" -> finish(SpeakEvent.Failed(ConnectionLostException(o.str("message")?.let { verbatim(it) } ?: msg(MsgId.SPEAK_FAILED))))
                }
            } catch (e: Throwable) {
                // A frame we cannot read is not worth killing the app for; the next ones may be fine.
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            try {
                if (bytes.size > 0 && !finished.get()) channel.trySend(SpeakEvent.Audio(bytes.toByteArray()))
            } catch (e: Throwable) {
                // see above
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(code, reason) }
            finish(SpeakEvent.Failed(ConnectionLostException(msg(MsgId.SPEAK_SERVER_ENDED, code))))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            finish(SpeakEvent.Failed(ConnectionLostException(msg(MsgId.SPEAK_CLOSED, code))))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val error: Throwable = when (response?.code) {
                401, 403 -> AuthException(msg(MsgId.AUTH_EXPIRED))
                else -> ConnectionLostException(verbatim(t.message ?: t.javaClass.simpleName), t)
            }
            finish(SpeakEvent.Failed(error))
        }
    }

    companion object {
        /**
         * Dials `/api/audio/speak-stream` with a fresh single-use ticket. Like `/api/ws` the gate needs *both*
         * subprotocols; the ticket alone is refused with 403. Text sent right away is queued by OkHttp until the
         * upgrade finishes, so there is no handshake to wait for here.
         */
        suspend fun open(http: GatewayHttp, profile: String? = null): WsSpeakConnection {
            val ticket = http.mintTicket()
            val conn = WsSpeakConnection()
            // 0.14: the voice sample names the agent (`?profile=`, like /api/pty): the server resolves its TTS from that profile's config.
            val url = http.url("api/audio/speak-stream").let { u -> if (profile.isNullOrBlank()) u else u.newBuilder().addQueryParameter("profile", profile).build() }
            val req = Request.Builder()
                .url(url)
                .header("Sec-WebSocket-Protocol", "${WsLink.SUBPROTOCOL}, ${WsLink.TICKET_PREFIX}$ticket")
                .build()
            conn.socket = http.client.newWebSocket(req, conn.listener)
            return conn
        }
    }
}
