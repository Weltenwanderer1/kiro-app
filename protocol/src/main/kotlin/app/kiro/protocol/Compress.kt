package app.kiro.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * What `session.mutate` with `operation:"compress"` answered (live fixture `25_session_compress`). The session id stays the
 * same (only the server-side target changes), so the chat just carries on; this is only about what to tell the user.
 */
sealed interface CompressResult {
    /** Compressed: message counts and the approximate request size before/after (each null if the server's text did not parse). */
    data class Done(
        val messagesBefore: Long?, val messagesAfter: Long?,
        val tokensBefore: Long?, val tokensAfter: Long?,
        val fallbackUsed: Boolean = false,
    ) : CompressResult

    /** Too short to compress. */
    data object Noop : CompressResult

    /** `--preview`: nothing changed. [head] messages would be summarised, the last [tail] stay; [lines] is the server's own text. */
    data class Preview(val lines: List<String>, val head: Long?, val tail: Long?, val total: Long?, val tokens: Long?) : CompressResult

    /** The server stopped on its own (summary model failed or timed out); the chat is unchanged. */
    data object Aborted : CompressResult

    /** The summary would not have been shorter than what it replaces; the chat is unchanged. */
    data object Refused : CompressResult

    /** The short line for the chat, as a typed text. Never the server's English text. */
    fun text(): UiText = when (this) {
        is Done -> {
            val base = when {
                messagesBefore != null && messagesAfter != null && tokensBefore != null && tokensAfter != null ->
                    msg(MsgId.COMPRESS_DONE_MSGS_TOKENS, messagesBefore, messagesAfter, kTokens(tokensBefore), kTokens(tokensAfter))
                messagesBefore != null && messagesAfter != null -> msg(MsgId.COMPRESS_DONE_MSGS, messagesBefore, messagesAfter)
                tokensBefore != null && tokensAfter != null -> msg(MsgId.COMPRESS_DONE_TOKENS, kTokens(tokensBefore), kTokens(tokensAfter))
                else -> msg(MsgId.COMPRESS_DONE)
            }
            if (fallbackUsed) msg(MsgId.COMPRESS_FALLBACK, base) else base
        }
        Noop -> msg(MsgId.COMPRESS_NOOP)
        Aborted -> msg(MsgId.COMPRESS_ABORTED)
        Refused -> msg(MsgId.COMPRESS_REFUSED)
        is Preview ->
            if (head == null) msg(MsgId.COMPRESS_PREVIEW_LINES, lines.joinToString("\n"))
            else {
                var line = if (total != null) msg(MsgId.COMPRESS_PREVIEW_OF, head, total) else msg(MsgId.COMPRESS_PREVIEW, head)
                if (tail != null && tail > 0) line = msg(MsgId.COMPRESS_PREVIEW_TAIL, line, tail)
                if (tokens != null) line = msg(MsgId.COMPRESS_PREVIEW_TOKENS, line, kTokens(tokens))
                line
            }
    }

    companion object {
        private val ARROW_NUMBERS = Regex("""(\d[\d.,]*)\s*→\s*~?(\d[\d.,]*)""")
        private val TOKENS_IN_LINE = Regex("""~(\d[\d.,]*)\s*tokens""", RegexOption.IGNORE_CASE)

        /** Reads the `session.mutate` answer of `compress`. Anything unexpected still gives a sensible [Done]/[Preview], never throws. */
        fun parse(o: JsonObject): CompressResult {
            val summary = o.obj("summary")
            if (o.str("status") == "preview") {
                val lines = o.arr("lines").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                return Preview(lines, o.long("head_count"), o.long("tail_count"), o.long("message_count"), lines.firstNotNullOfOrNull { l -> TOKENS_IN_LINE.find(l)?.let { num(it.groupValues[1]) } })
            }
            if (o.str("status") == "noop" || summary?.bool("noop") == true) return Noop
            if (summary?.bool("aborted") == true) return Aborted
            if (summary?.bool("refused_would_grow") == true) return Refused
            val msgs = summary?.str("headline")?.let { ARROW_NUMBERS.find(it) }
            val toks = summary?.str("token_line")?.let { ARROW_NUMBERS.find(it) }
            return Done(
                msgs?.let { num(it.groupValues[1]) }, msgs?.let { num(it.groupValues[2]) },
                toks?.let { num(it.groupValues[1]) }, toks?.let { num(it.groupValues[2]) },
                fallbackUsed = summary?.bool("fallback_used") == true,
            )
        }

        private fun num(s: String): Long? = s.filter { it.isDigit() }.toLongOrNull()

        /** 76774 -> "77k", 971 -> "971". */
        internal fun kTokens(n: Long): String = if (n >= 1000) "${(n + 500) / 1000}k" else n.toString()
    }
}
