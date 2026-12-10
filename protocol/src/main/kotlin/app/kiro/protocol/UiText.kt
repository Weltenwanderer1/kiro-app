package app.kiro.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * A text the user will read, without a language (0.9.12). The protocol module is pure Kotlin and has no Android resources,
 * so it never builds a finished sentence: it says *what* happened ([Msg] with its values) and the app turns that into
 * words with the resources of the chosen language (`app.kiro.i18n.UiTexts`). Texts that come from the server are
 * [Verbatim] and stay as the server sent them.
 */
sealed interface UiText {
    /**
     * A message the app owns. [args] fill the placeholders of its resource in order; each is a [String], an [Int], a [Long]
     * or another [UiText] (resolved first, so messages nest: "No connection – <what failed>").
     */
    data class Msg(val id: MsgId, val args: List<Any> = emptyList()) : UiText

    /** Text as it is: from the server, a name, a number, a symbol. Never translated. */
    data class Verbatim(val text: String) : UiText

    /** Several texts one after the other, [separator] between them. */
    data class Joined(val parts: List<UiText>, val separator: String = "") : UiText

    /** A short English-ish line for logs and exception messages. Never shown to the user. */
    fun debug(): String = when (this) {
        is Verbatim -> text
        is Joined -> parts.joinToString(separator) { it.debug() }
        is Msg -> if (args.isEmpty()) id.name.lowercase() else id.name.lowercase() + args.joinToString(prefix = "(", postfix = ")") { (it as? UiText)?.debug() ?: it.toString() }
    }

    /** True when there is nothing to show. */
    val isBlank: Boolean get() = this is Verbatim && text.isBlank()

    companion object {
        fun of(text: String): UiText = Verbatim(text)

        /**
         * A text to keep in a file (the send queue stores why a message was refused): the id and the values, not the words,
         * so a changed language changes the words. A [Verbatim] is stored as plain text, which is also how it was stored before 0.9.12.
         */
        fun encode(t: UiText): String = when (t) {
            is Verbatim -> if (t.text.startsWith("{")) buildJsonObject { put("v", t.text) }.toString() else t.text
            is Joined -> buildJsonObject {
                put("j", buildJsonArray { t.parts.forEach { add(Json.parseToJsonElement(encodeAsJson(it))) } })
                put("s", t.separator)
            }.toString()
            is Msg -> encodeAsJson(t)
        }

        private fun encodeAsJson(t: UiText): String = when (t) {
            is Verbatim -> buildJsonObject { put("v", t.text) }.toString()
            is Joined -> encode(t)
            is Msg -> buildJsonObject {
                put("m", t.id.name)
                put("a", buildJsonArray {
                    t.args.forEach { a ->
                        when (a) {
                            is UiText -> add(Json.parseToJsonElement(encodeAsJson(a)))
                            is Int -> add(JsonPrimitive(a))
                            is Long -> add(JsonPrimitive(a))
                            else -> add(JsonPrimitive(a.toString()))
                        }
                    }
                })
            }.toString()
        }

        /** Reads what [encode] wrote. Anything else (an old German line) is plain [Verbatim]. */
        fun decode(s: String?): UiText? {
            if (s == null) return null
            if (!s.startsWith("{")) return Verbatim(s)
            return try {
                fromJson(Json.parseToJsonElement(s)) ?: Verbatim(s)
            } catch (e: Exception) {
                Verbatim(s)
            }
        }

        private fun fromJson(e: kotlinx.serialization.json.JsonElement): UiText? {
            val o = e as? JsonObject ?: return null
            o["v"]?.let { return Verbatim((it as? JsonPrimitive)?.contentOrNull ?: return null) }
            o["j"]?.let { arr ->
                val parts = (arr as? JsonArray)?.map { fromJson(it) ?: return null } ?: return null
                return Joined(parts, (o["s"] as? JsonPrimitive)?.contentOrNull.orEmpty())
            }
            val id = (o["m"] as? JsonPrimitive)?.contentOrNull?.let { n -> MsgId.entries.firstOrNull { it.name == n } } ?: return null
            val args = (o["a"] as? JsonArray).orEmpty().map { a ->
                when {
                    a is JsonObject -> fromJson(a) ?: return null
                    a is JsonPrimitive && a.isString -> a.content
                    a is JsonPrimitive -> a.content.toLongOrNull()?.let { l -> if (l in Int.MIN_VALUE..Int.MAX_VALUE) l.toInt() else l } ?: a.content
                    else -> return null
                }
            }
            return Msg(id, args)
        }
    }
}

/** Shorthand for [UiText.Msg]. */
fun msg(id: MsgId, vararg args: Any): UiText = UiText.Msg(id, args.toList())

/** Shorthand for [UiText.Verbatim]. */
fun verbatim(text: String): UiText = UiText.Verbatim(text)

/**
 * The texts the protocol module can say. The app maps each one to a string resource named `p_<id in lower case>`
 * (`app.kiro.i18n.UiTexts`); a test makes sure every id has one in English, German and Spanish with matching placeholders.
 * The comment names the values ([UiText.Msg.args]) in order.
 */
enum class MsgId {
    // ---- compress ----
    COMPRESS_DONE, // -
    COMPRESS_DONE_MSGS, // messages before, after
    COMPRESS_DONE_MSGS_TOKENS, // messages before, after; tokens before, after (e.g. "77k")
    COMPRESS_DONE_TOKENS, // tokens before, after
    COMPRESS_FALLBACK, // the line, then "simplified summary" is added
    COMPRESS_NOOP,
    COMPRESS_ABORTED,
    COMPRESS_REFUSED,
    COMPRESS_PREVIEW_LINES, // the server's lines
    COMPRESS_PREVIEW, // messages that would be compressed
    COMPRESS_PREVIEW_OF, // messages that would be compressed, total
    COMPRESS_PREVIEW_TAIL, // the line, the number of messages that stay
    COMPRESS_PREVIEW_TOKENS, // the line, tokens in the context
    COMPRESS_BUSY,
    COMPRESS_FAILED_SERVER,
    COMPRESS_FAILED_WITH, // the server's reason
    COMPRESS_FAILED,
    COMPRESS_CONFLICT,

    // ---- models ----
    LIVE_MODEL_GONE, // the model's short name
    LIVE_HAIKU_GONE,
    LIVE_SUMMARY, // model, depth
    THINKING_OFF,
    THINKING_DEPTH, // the depth word
    MODEL_DEFAULT_NAMED, // the model's name
    MODEL_DEFAULT,
    MODEL_HAIKU_NAME,
    MODEL_CHIP_EMPTY,
    EFFORT_LOW,
    EFFORT_MEDIUM,
    EFFORT_HIGH,
    EFFORT_CHOICE_OFF,
    EFFORT_CHOICE_LOW,
    EFFORT_CHOICE_MEDIUM,
    EFFORT_CHOICE_HIGH,
    PROVIDER_CLAUDE,
    PROVIDER_MISTRAL,

    // ---- chat ----
    PROMPT_APPROVAL,
    PROMPT_CLARIFY,
    NOTICE_INTERRUPTED,
    SESSION_NEW_TITLE,
    ORIGIN_AUTOMATIC,
    TOO_MANY_IMAGES,
    LOAD_CHAT_FAILED,
    SYNC_FAILED,
    RELOAD_FAILED,
    LOAD_OLDER_FAILED,
    NO_CONNECTION_YET,
    QUEUE_UNAVAILABLE,
    ATTACHMENT_UNREADABLE,
    SEND_FAILED,
    LOAD_COMMANDS_FAILED,
    COMMANDS_ONLINE_ONLY,
    CHAT_READ_ONLY,
    QUEUE_USAGE,
    COMMAND_TERMINAL_ONLY,
    COMMAND_SEND_FAILED,
    COMMAND_FAILED,
    ALIAS_NO_TARGET,
    NO_OUTPUT,
    INTERRUPT_FAILED,
    STEER_FAILED,
    STEER_REJECTED,
    RPC_NO_OBJECT, // the method
    PROMPT_CLOSED,
    ANSWER_SEND_FAILED,
    LOAD_MODELS_FAILED,
    MODEL_CONFLICT,
    MODEL_PICK_FAILED,
    READONLY_REFERENCE, // origin ("Telegram"), title
    NO_CONNECTION_THEN, // what failed
    REASON_COLON, // what failed, the server's reason
    SERVER_REPORTS_ERROR, // what failed
    AUTH_EXPIRED,
    SLASH_NEW,
    SLASH_RESTART,
    SLASH_QUEUE,
    SLASH_COMPRESS,
    SLASH_UPDATE,
    SLASH_USAGE_QUEUE,
    SLASH_USAGE_COMPRESS,

    // ---- session list ----
    LOAD_SESSIONS_FAILED,
    LOAD_MORE_SESSIONS_FAILED,
    DELETE_FAILED,
    PIN_FAILED,
    UNPIN_FAILED,
    RENAME_FAILED,
    RENAME_REFUSED,

    // ---- restart ----
    RESTART_FAILED,
    RESTART_NO_RETURN,
    RESTART_NOT_OFFERED,
    RESTART_REFUSED_HTTP, // HTTP code

    // ---- Hermes update ----
    UPDATE_NOT_OFFERED,
    UPDATE_RUNNING,
    UPDATE_START_FAILED,
    UPDATE_STARTED,
    UPDATE_LOCK_HELD,
    UPDATE_FAILED_EXIT, // exit code
    UPDATE_FAILED_OUTCOME, // outcome word of the receipt
    UPDATE_STATUS_UNKNOWN,
    UPDATE_NOT_POSSIBLE,
    UPDATE_NOT_POSSIBLE_WHY, // the server's text
    UPDATE_REFUSED, // the reason (one of the next four)
    UPDATE_REFUSED_CMD, // the reason, the command to run by hand
    UPDATE_REFUSED_COMMIT,
    UPDATE_REFUSED_EXTERNAL,
    UPDATE_REFUSED_PACKAGE,
    UPDATE_REFUSED_OTHER,
    UPDATE_CHECK_FAILED,
    UPDATE_CURRENT,
    UPDATE_CURRENT_VERSION, // version
    UPDATE_DONE,
    UPDATE_DONE_VERSIONS, // version before, after

    // ---- connection ----
    VPN_OFF,
    CLEARTEXT_REFUSED,
    NOT_CONNECTED,
    CONNECTION_LOST,
    CONNECTION_ENDED,
    CONNECTION_CLOSED, // close code
    SERVER_CLOSED, // close code
    SERVER_SILENT,
    CONNECT_FAILED,
    NO_REPLY_TO, // the method
    EVENT_BUFFER_FULL,
    AUTH_BAD_CREDENTIALS,
    AUTH_RATE_LIMITED,
    AUTH_NO_PASSWORD_LOGIN,
    AUTH_NO_PASSWORD_PROVIDER,
    LOGIN_FAILED_HTTP, // HTTP code
    SERVER_NO_PROVIDERS,
    SERVER_HTTP, // HTTP code
    TICKET_MISSING,
    TICKET_FAILED_HTTP, // HTTP code
    FILE_NOT_FOUND,
    DOWNLOAD_FAILED_HTTP, // HTTP code
    STT_FAILED_HTTP, // HTTP code
    STT_NOT_JSON,
    NOT_JSON,
    NET_TIMEOUT,
    NET_UNKNOWN_HOST,
    NET_REFUSED,
    NET_ERROR, // exception class name
    UPLOAD_IMAGE_NO_PATH,
    UPLOAD_FILE_NO_REF,
    SPEAK_FAILED,
    SPEAK_SERVER_ENDED, // close code
    SPEAK_CLOSED, // close code

    // ---- scheduled messages ----
    WHEN_TODAY, // the clock
    WHEN_TOMORROW,
    WHEN_YESTERDAY,
    WHEN_DATE, // weekday, day, month, clock
    WHEN_DATE_YEAR, // weekday, day, month, year, clock
    DAY_MON,
    DAY_TUE,
    DAY_WED,
    DAY_THU,
    DAY_FRI,
    DAY_SAT,
    DAY_SUN,
    SCHEDULED_FOR, // when
    SCHEDULED_SENT, // when
    SCHEDULED_SENT_LATE, // when it was planned, the clock it went out
    SCHEDULE_PAST,
    SCHEDULE_COMMAND,
}
