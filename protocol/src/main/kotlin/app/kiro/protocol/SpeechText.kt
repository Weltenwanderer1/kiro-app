package app.kiro.protocol

/**
 * Turns an answer that is written for the eye into text that is fine to read aloud, while it streams in.
 *
 * Dropped: fenced code blocks, `MEDIA:` lines (file hand-offs of the agent), table rows, horizontal rules, URLs,
 * images, HTML tags and emojis. Stripped to their words: Markdown emphasis, headings, bullets, quotes, inline code and
 * link texts. Whatever the answer says stays in the chat; this only decides what the voice reads.
 *
 * Streaming: [feed] takes the text deltas as they come and returns the part that is complete enough to speak —
 * whole sentences, never half a link or half a `MEDIA:` line. The rest waits for more text ([flushIdle] releases a
 * sentence that already ends in punctuation when the model pauses, [finish] releases everything). Pure and
 * synchronous, so it is tested without audio.
 */
class SpeechTextFilter {
    private enum class Kind { UNKNOWN, TEXT, DROP }

    private val buf = StringBuilder()
    private var inFence = false
    private var kind = Kind.UNKNOWN

    /** Takes the next delta; returns speakable text (possibly empty). */
    fun feed(delta: String): String {
        if (delta.isEmpty()) return ""
        buf.append(delta)
        val out = StringBuilder()
        while (true) {
            val nl = buf.indexOf("\n")
            if (nl < 0) break
            val line = buf.substring(0, nl)
            buf.delete(0, nl + 1)
            emitLine(line, out)
            kind = Kind.UNKNOWN
        }
        emitSentences(out)
        return out.toString()
    }

    /** The model paused: a buffered sentence that already ends in punctuation is safe to speak now. */
    fun flushIdle(): String {
        val out = StringBuilder()
        val text = buf.toString()
        if (!inFence && classify(text) == Kind.TEXT && text.trimEnd().lastOrNull() in TERMINATORS && balanced(text)) {
            buf.setLength(0)
            appendUnit(text, out, closeSentence = false)
        }
        return out.toString()
    }

    /** End of the answer (or of one bubble): speaks whatever is left. Resets the line state, keeps nothing. */
    fun finish(): String {
        val out = StringBuilder()
        if (buf.isNotEmpty()) {
            val line = buf.toString()
            buf.setLength(0)
            emitLine(line, out)
        }
        kind = Kind.UNKNOWN
        inFence = false
        return out.toString()
    }

    // ---- lines ---------------------------------------------------------------------------------------------------------

    private fun emitLine(line: String, out: StringBuilder) {
        val t = line.trim()
        if (t.startsWith("```") || t.startsWith("~~~")) { inFence = !inFence; return }
        if (inFence) return
        if (classify(line) != Kind.TEXT) return
        appendUnit(line, out, closeSentence = true)
    }

    /** Decides from the start of a line whether it is speech; UNKNOWN while the start is still ambiguous. */
    private fun classify(text: String): Kind {
        if (kind != Kind.UNKNOWN) return kind
        val t = text.trimStart()
        val k = when {
            t.isEmpty() -> Kind.UNKNOWN
            t.startsWith("|") -> Kind.DROP
            t.startsWith("MEDIA:") -> Kind.DROP
            t.length < 6 && "MEDIA:".startsWith(t) -> Kind.UNKNOWN
            t.length < 3 && (t.all { it == '`' } || t.all { it == '~' }) -> Kind.UNKNOWN
            HORIZONTAL_RULE.matches(t) -> Kind.DROP
            else -> Kind.TEXT
        }
        if (k != Kind.UNKNOWN) kind = k
        return k
    }

    // ---- the unfinished line: only whole sentences -------------------------------------------------------------------

    private fun emitSentences(out: StringBuilder) {
        if (buf.isEmpty()) return
        val text = buf.toString()
        // A fence line may still be growing; inside a fence nothing is spoken at all.
        if (inFence) return
        val t = text.trimStart()
        if (t.startsWith("```") || t.startsWith("~~~")) return
        if (classify(text) != Kind.TEXT) return
        var cut = -1
        var i = text.length - 2
        while (i >= 0) {
            if (text[i] in TERMINATORS && text[i + 1].isWhitespace() && balanced(text.substring(0, i + 1))) { cut = i + 1; break }
            i--
        }
        if (cut < 0) return
        val head = text.substring(0, cut)
        buf.delete(0, cut)
        appendUnit(head, out, closeSentence = false)
    }

    /** Brackets, backticks and emphasis stars are closed: the text before the cut holds no half link or half code span. */
    private fun balanced(s: String): Boolean {
        var square = 0
        var round = 0
        var ticks = 0
        var stars = 0
        for (c in s) when (c) {
            '[' -> square++
            ']' -> square--
            '(' -> round++
            ')' -> round--
            '`' -> ticks++
            '*' -> stars++
        }
        return square <= 0 && round <= 0 && ticks % 2 == 0 && stars % 2 == 0
    }

    private fun appendUnit(raw: String, out: StringBuilder, closeSentence: Boolean) {
        var s = SpeechText.inline(raw)
        if (s.isEmpty()) return
        if (closeSentence && s.last() !in TERMINATORS) s += "."
        out.append(s).append(if (closeSentence) "\n" else " ")
    }

    private companion object {
        val TERMINATORS = setOf('.', '!', '?', '…', ':', ';')
        val HORIZONTAL_RULE = Regex("^([-*_]\\s*){3,}$")
    }
}

object SpeechText {
    /** The whole answer at once (tests, previews). */
    fun clean(text: String): String {
        val f = SpeechTextFilter()
        return (f.feed(text) + f.finish()).replace(Regex("[ \\t]+\\n"), "\n").trim()
    }

    private val IMAGE = Regex("!\\[[^\\]]*]\\([^)]*\\)")
    private val LINK = Regex("\\[([^\\]]*)]\\([^)]*\\)")
    private val URL = Regex("(?:https?://|www\\.)[^\\s)\\]>]+")
    private val HTML = Regex("</?[a-zA-Z][^>]*>")
    private val HEADING = Regex("^\\s{0,3}#{1,6}\\s*")
    private val QUOTE = Regex("^\\s{0,3}>+\\s?")
    private val BULLET = Regex("^\\s*[-*+•]\\s+")
    private val UNDERSCORES = Regex("(?<![\\p{L}\\p{N}])_+|_+(?![\\p{L}\\p{N}])")
    private val SPACES = Regex("\\s+")

    /** One line or sentence: Markdown and non-speech bits out, whitespace collapsed. */
    fun inline(raw: String): String {
        var s = raw
        s = IMAGE.replace(s, "")
        s = LINK.replace(s, "$1")
        s = URL.replace(s, "")
        s = HTML.replace(s, "")
        s = HEADING.replace(s, "")
        s = QUOTE.replace(s, "")
        s = BULLET.replace(s, "")
        s = s.replace("**", "").replace("~~", "").replace("`", "").replace("*", "")
        s = UNDERSCORES.replace(s, "")
        s = dropEmojis(s)
        return SPACES.replace(s, " ").trim()
    }

    private fun dropEmojis(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            if (isEmoji(cp)) continue
            sb.appendCodePoint(cp)
        }
        return sb.toString()
    }

    private fun isEmoji(cp: Int): Boolean =
        cp in 0x1F000..0x1FAFF || cp in 0x2600..0x27BF || cp in 0x2B00..0x2BFF || cp in 0x2300..0x23FF ||
            cp == 0xFE0F || cp == 0xFE0E || cp == 0x200D || cp in 0x1F1E6..0x1F1FF || cp in 0xE0020..0xE007F
}
