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

    /** The short German line for the chat. Never the server's English text. */
    fun text(): String = when (this) {
        is Done -> buildString {
            append("Komprimiert")
            if (messagesBefore != null && messagesAfter != null) append(": $messagesBefore → $messagesAfter Nachrichten")
            if (tokensBefore != null && tokensAfter != null) {
                append(if (messagesBefore != null && messagesAfter != null) ", " else ": ")
                append("ca. ${kTokens(tokensBefore)} → ${kTokens(tokensAfter)} Tokens")
            }
            if (fallbackUsed) append(" (vereinfachte Zusammenfassung)")
        }
        Noop -> "Nichts zu komprimieren, das Gespräch ist noch kurz"
        Aborted -> "Komprimieren abgebrochen, das Gespräch ist unverändert"
        Refused -> "Nicht komprimiert: Die Zusammenfassung wäre nicht kürzer, das Gespräch ist unverändert"
        is Preview ->
            if (head == null) "Vorschau, nichts geändert:\n" + lines.joinToString("\n")
            else buildString {
                append("Vorschau, nichts geändert: ")
                append(if (total != null) "$head von $total Nachrichten würden komprimiert" else "$head Nachrichten würden komprimiert")
                if (tail != null && tail > 0) append(", die letzten $tail bleiben")
                if (tokens != null) append(" (ca. ${kTokens(tokens)} Tokens im Kontext)")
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
