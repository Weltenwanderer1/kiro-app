package app.kiro.push

import app.kiro.data.Settings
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

/** Where the stream lives: the ntfy server, the topics the app reads (all of them in one stream). */
object NtfyEndpoint {
    /**
     * The two topics every install before 0.10 listened to. They are not a default any more (a fresh install starts with push off
     * and empty topic fields); [app.kiro.data.SettingsMigration] writes them for an install that existed, so it keeps working.
     * Reports and "Kiro ist fertig" for the inbox:
     */
    const val TOPIC = "kiro"

    /** Phone actions (0.4): only the server user may write to it, the app reads it anonymously like [TOPIC]. */
    const val ACTION_TOPIC = "kiro-act"
    const val DEFAULT_PORT = 2586

    private val TOPIC_NAME = Regex("^[A-Za-z0-9_-]{1,64}$")

    fun validPort(p: Int) = p in 1..65535

    /** A topic name as ntfy takes it (letters, digits, `_`, `-`, at most 64), or "" for anything else. */
    fun cleanTopic(input: String?): String = input?.trim()?.takeIf { TOPIC_NAME.matches(it) } ?: ""

    /** Topics typed as "a, b" or "a b": the valid ones, without duplicates, at most five. */
    fun parseTopics(input: String?): List<String> =
        input.orEmpty().split(',', ' ', ';', '\n').map { cleanTopic(it) }.filter { it.isNotEmpty() }.distinct().take(5)

    /**
     * `<scheme>://<gateway host>:<port>/kiro,kiro-act/json[?since=...]`, or null when [serverUrl] is not a usable URL: the form
     * every install before 0.10 used (the ntfy server runs on the gateway's host).
     * [since] is a message id, or (before the first message ever came) a unix time in seconds; one cursor serves all
     * topics (ntfy message ids order across topics).
     */
    fun url(serverUrl: String, port: Int, since: String? = null): HttpUrl? {
        val base = serverUrl.toHttpUrlOrNull() ?: return null
        if (!validPort(port)) return null
        return streamUrl(base, port, listOf(TOPIC, ACTION_TOPIC), since)
    }

    /**
     * The stream of the settings (0.10): with a [ntfyUrl] that server (its path stays, so a ntfy behind a reverse proxy at
     * `/ntfy` works), otherwise the gateway's host with [port] as in [url]. [topics] are all read in one stream; none = null.
     */
    fun streamUrl(serverUrl: String, ntfyUrl: String, port: Int, topics: List<String>, since: String? = null): HttpUrl? {
        if (topics.isEmpty()) return null
        if (ntfyUrl.isBlank()) {
            val base = serverUrl.toHttpUrlOrNull() ?: return null
            if (!validPort(port)) return null
            return streamUrl(base, port, topics, since)
        }
        val custom = Settings.normalizeServerUrl(ntfyUrl)?.toHttpUrlOrNull() ?: return null
        val prefix = custom.encodedPath.trimEnd('/')
        return custom.newBuilder()
            .encodedPath("$prefix/${topics.joinToString(",")}/json")
            .query(null)
            .fragment(null)
            .apply { if (!since.isNullOrBlank()) addQueryParameter("since", since) }
            .build()
    }

    private fun streamUrl(base: HttpUrl, port: Int, topics: List<String>, since: String?): HttpUrl =
        base.newBuilder()
            .port(port)
            .encodedPath("/${topics.joinToString(",")}/json")
            .query(null)
            .fragment(null)
            .apply { if (!since.isNullOrBlank()) addQueryParameter("since", since) }
            .build()
}

/** The retry ladder of the push stream: 2, 5, 10, 30, then 60 s. */
class PushBackoff(private val stepsMs: List<Long> = listOf(2_000, 5_000, 10_000, 30_000, 60_000)) {
    fun delayFor(attempt: Int): Long = stepsMs[(attempt - 1).coerceIn(0, stepsMs.lastIndex)]
}
