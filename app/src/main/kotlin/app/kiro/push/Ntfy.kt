package app.kiro.push

import app.kiro.protocol.GatewayJson
import app.kiro.protocol.arr
import app.kiro.protocol.long
import app.kiro.protocol.str
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** One message of the ntfy topic. [time] is epoch seconds (ntfy's own clock). */
data class NtfyMessage(
    val id: String,
    val time: Long,
    val title: String?,
    val message: String,
    /** 1 (min) .. 5 (max); 3 when the sender did not say. */
    val priority: Int = 3,
    /** The topic it came on: `kiro` (reports for the inbox) or `kiro-act` (phone actions). */
    val topic: String = NtfyEndpoint.TOPIC,
    /** ntfy tags of the message (lower case); `bericht` marks a cron report (0.5). */
    val tags: List<String> = emptyList(),
)

/** One line of the `/json` stream. Anything that is not a plain message is told apart so the caller can ignore it. */
sealed interface NtfyLine {
    data class Message(val message: NtfyMessage) : NtfyLine

    /** The server confirmed the subscription (also carries the server clock). */
    data class Open(val time: Long?) : NtfyLine
    data object Keepalive : NtfyLine

    /** Empty, broken or of an event type the app does not use (`poll_request`, ...). Never an error. */
    data object Ignored : NtfyLine
}

object NtfyParser {
    private const val MAX_MESSAGE_CHARS = 8_000
    private const val MAX_TAGS = 10

    /** Never throws: a line the server garbled must not end the stream. */
    fun parse(line: String): NtfyLine {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return NtfyLine.Ignored
        val obj = try {
            GatewayJson.parseToJsonElement(trimmed) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return NtfyLine.Ignored
        return when (obj.str("event")) {
            "keepalive" -> NtfyLine.Keepalive
            "open" -> NtfyLine.Open(obj.long("time"))
            "message" -> {
                val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return NtfyLine.Ignored
                val text = obj.str("message").orEmpty()
                NtfyLine.Message(
                    NtfyMessage(
                        id = id,
                        time = obj.long("time") ?: 0L,
                        title = obj.str("title")?.takeIf { it.isNotBlank() },
                        message = text.take(MAX_MESSAGE_CHARS),
                        priority = (obj.long("priority")?.toInt() ?: 3).coerceIn(1, 5),
                        topic = obj.str("topic")?.takeIf { it.isNotBlank() } ?: NtfyEndpoint.TOPIC,
                        tags = obj.arr("tags").orEmpty().mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.lowercase()?.takeIf { t -> t.isNotEmpty() } }.take(MAX_TAGS),
                    ),
                )
            }
            else -> NtfyLine.Ignored
        }
    }
}

/** Where the stream lives: the gateway's host, the ntfy port, the two topics the app reads (both in one stream). */
object NtfyEndpoint {
    /** Reports and "Kiro ist fertig" for the inbox. */
    const val TOPIC = "kiro"

    /** Phone actions (0.4): only the server user may write to it, the app reads it anonymously like [TOPIC]. */
    const val ACTION_TOPIC = "kiro-act"
    const val DEFAULT_PORT = 2586

    fun validPort(p: Int) = p in 1..65535

    /**
     * `<scheme>://<gateway host>:<port>/kiro,kiro-act/json[?since=...]`, or null when [serverUrl] is not a usable URL.
     * [since] is a message id, or (before the first message ever came) a unix time in seconds; one cursor serves both
     * topics (ntfy message ids order across topics).
     */
    fun url(serverUrl: String, port: Int, since: String? = null): HttpUrl? {
        val base = serverUrl.toHttpUrlOrNull() ?: return null
        if (!validPort(port)) return null
        return base.newBuilder()
            .port(port)
            .encodedPath("/$TOPIC,$ACTION_TOPIC/json")
            .query(null)
            .fragment(null)
            .apply { if (!since.isNullOrBlank()) addQueryParameter("since", since) }
            .build()
    }
}

/** The retry ladder of the push stream: 2, 5, 10, 30, then 60 s. */
class PushBackoff(private val stepsMs: List<Long> = listOf(2_000, 5_000, 10_000, 30_000, 60_000)) {
    fun delayFor(attempt: Int): Long = stepsMs[(attempt - 1).coerceIn(0, stepsMs.lastIndex)]
}
