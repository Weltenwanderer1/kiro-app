package app.kiro.car

import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.protocol.SpeechText

/**
 * What Android Auto reads aloud: the text of a reply notification (0.9.3). It is the spoken form of the answer that the voice mode
 * already uses ([SpeechText]: no Markdown marks, code blocks, tables, links, emojis), joined to one running text and cut to a length
 * that is still pleasant to listen to. The whole answer stays in the chat in the app.
 */
object CarText {
    /** Longest notification text. About 40 seconds of speech; more is not read at the wheel anyway. */
    const val MAX_CHARS = 500

    /** A cut is made at a sentence end only if that leaves at least this much text, else at a word. */
    private const val MIN_SENTENCE_CHARS = 150

    /** The fixed sentences, in the active language (read when needed, so they follow a language switch). */
    val ONLY_CODE: String get() = Lang.s(R.string.car_only_code)
    val CODE_IN_APP: String get() = Lang.s(R.string.car_code_in_app)
    val REST_IN_APP: String get() = Lang.s(R.string.car_rest_in_app)

    /** Blank in, blank out (nothing to announce). */
    fun forNotification(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val spoken = SpeechText.clean(raw).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        if (spoken.isEmpty()) return ONLY_CODE
        val note = if (droppedCodeOrTable(raw)) " $CODE_IN_APP" else ""
        if (spoken.length + note.length <= MAX_CHARS) return spoken + note
        return cut(spoken, MAX_CHARS - REST_IN_APP.length - 1 - note.length) + " $REST_IN_APP" + note
    }

    /** Something the voice does not read was in the answer: a fenced block or a table row. */
    private fun droppedCodeOrTable(raw: String): Boolean =
        raw.lineSequence().map { it.trim() }.any { it.startsWith("```") || it.startsWith("~~~") || it.startsWith("|") }

    /** At the last sentence end that leaves enough text, otherwise at the last word; never inside a number like "3.5". */
    private fun cut(text: String, max: Int): String {
        var end = -1
        var i = max.coerceAtMost(text.length - 1)
        while (i >= MIN_SENTENCE_CHARS) {
            if (text[i - 1] in SENTENCE_ENDS && text[i].isWhitespace()) { end = i; break }
            i--
        }
        if (end > 0) return text.substring(0, end).trimEnd()
        val space = text.lastIndexOf(' ', max)
        val head = if (space > MIN_SENTENCE_CHARS) text.substring(0, space) else text.substring(0, max)
        return head.trimEnd(',', ';', ':', ' ', '-') + "…"
    }

    private val SENTENCE_ENDS = setOf('.', '!', '?', '…')
}
