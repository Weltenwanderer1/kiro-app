package app.kiro.markdown

/** Inline run with its formatting. Pure data so the parser is unit-tested without Compose. */
data class Span(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val code: Boolean = false,
    val strike: Boolean = false,
    val link: String? = null,
)

enum class Align { START, CENTER, END }

sealed interface Block {
    data class Heading(val level: Int, val spans: List<Span>) : Block
    data class Paragraph(val spans: List<Span>) : Block
    data class Code(val lang: String, val text: String, val closed: Boolean) : Block
    data class ListItem(val depth: Int, val marker: String, val spans: List<Span>) : Block
    data class Quote(val spans: List<Span>) : Block
    data class Table(val header: List<List<Span>>, val aligns: List<Align>, val rows: List<List<List<Span>>>) : Block
    data object Rule : Block
}

/**
 * A small Markdown dialect for chat: headings, paragraphs, fenced code, bullet/numbered lists, quotes, tables,
 * rules, and inline bold/italic/code/strike/links. An unclosed code fence runs to the end (the text may still be
 * streaming), and unmatched inline markers stay literal.
 */
object Markdown {
    private val fence = Regex("""^\s*(```|~~~)\s*([\w+#.-]*)\s*$""")
    private val heading = Regex("""^(#{1,6})\s+(.*?)\s*#*\s*$""")
    private val bullet = Regex("""^(\s*)([-*+])\s+(.*)$""")
    private val numbered = Regex("""^(\s*)(\d{1,3})[.)]\s+(.*)$""")
    private val quote = Regex("""^\s*>\s?(.*)$""")
    private val rule = Regex("""^\s*([-*_])(\s*\1){2,}\s*$""")
    private val tableSep = Regex("""^\s*\|?\s*:?-{1,}:?\s*(\|\s*:?-{1,}:?\s*)*\|?\s*$""")

    fun parse(src: String): List<Block> {
        val lines = src.replace("\r\n", "\n").split('\n')
        val out = mutableListOf<Block>()
        val para = mutableListOf<String>()
        fun flush() {
            if (para.isNotEmpty()) {
                out += Block.Paragraph(inline(para.joinToString("\n")))
                para.clear()
            }
        }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val f = fence.matchEntire(line)
            if (f != null) {
                flush()
                val buf = mutableListOf<String>()
                var j = i + 1
                var closed = false
                while (j < lines.size) {
                    if (lines[j].trim().startsWith(f.groupValues[1])) { closed = true; break }
                    buf += lines[j]
                    j++
                }
                out += Block.Code(f.groupValues[2], buf.joinToString("\n"), closed)
                i = if (closed) j + 1 else j
                continue
            }
            if (line.isBlank()) { flush(); i++; continue }
            if (i + 1 < lines.size && line.contains('|') && tableSep.matches(lines[i + 1]) && lines[i + 1].contains('-')) {
                flush()
                val header = cells(line)
                val aligns = cells(lines[i + 1]).map { c ->
                    val t = c.trim()
                    when { t.startsWith(":") && t.endsWith(":") -> Align.CENTER; t.endsWith(":") -> Align.END; else -> Align.START }
                }
                val rows = mutableListOf<List<List<Span>>>()
                var j = i + 2
                while (j < lines.size && lines[j].isNotBlank() && lines[j].contains('|')) {
                    rows += cells(lines[j]).map { inline(it) }
                    j++
                }
                out += Block.Table(header.map { inline(it) }, aligns, rows)
                i = j
                continue
            }
            val h = heading.matchEntire(line)
            if (h != null) { flush(); out += Block.Heading(h.groupValues[1].length, inline(h.groupValues[2])); i++; continue }
            if (rule.matches(line)) { flush(); out += Block.Rule; i++; continue }
            val q = quote.matchEntire(line)
            if (q != null) { flush(); out += Block.Quote(inline(q.groupValues[1])); i++; continue }
            val b = bullet.matchEntire(line)
            if (b != null) { flush(); out += Block.ListItem(b.groupValues[1].length / 2, "•", inline(b.groupValues[3])); i++; continue }
            val n = numbered.matchEntire(line)
            if (n != null) { flush(); out += Block.ListItem(n.groupValues[1].length / 2, n.groupValues[2] + ".", inline(n.groupValues[3])); i++; continue }
            para += line
            i++
        }
        flush()
        return out
    }

    private fun cells(line: String): List<String> {
        var t = line.trim()
        if (t.startsWith("|")) t = t.drop(1)
        if (t.endsWith("|") && !t.endsWith("\\|")) t = t.dropLast(1)
        return t.split(Regex("""(?<!\\)\|""")).map { it.trim().replace("\\|", "|") }
    }

    private val linkRe = Regex("""^\[([^\]\n]+)]\((\S+?)\)""")
    private val autoLink = Regex("""^https?://[^\s<>)\]]+""")

    fun inline(s: String): List<Span> {
        val spans = mutableListOf<Span>()
        val buf = StringBuilder()
        var bold = false
        var italic = false
        var strike = false
        fun emit() {
            if (buf.isNotEmpty()) { spans += Span(buf.toString(), bold, italic, false, strike); buf.setLength(0) }
        }
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val rest = s.substring(i)
            when {
                c == '\\' && i + 1 < s.length && s[i + 1] in "\\`*_{}[]()#+-.!|~" -> { buf.append(s[i + 1]); i += 2 }
                c == '`' -> {
                    val ticks = rest.takeWhile { it == '`' }.length
                    val close = s.indexOf("`".repeat(ticks), i + ticks)
                    if (close > 0) {
                        emit(); spans += Span(s.substring(i + ticks, close).trim(), bold, italic, code = true, strike = strike); i = close + ticks
                    } else { buf.append(c); i++ }
                }
                rest.startsWith("**") || rest.startsWith("__") -> {
                    val marker = rest.take(2)
                    if (bold || s.indexOf(marker, i + 2) > 0) { emit(); bold = !bold; i += 2 } else { buf.append(marker); i += 2 }
                }
                rest.startsWith("~~") -> {
                    if (strike || s.indexOf("~~", i + 2) > 0) { emit(); strike = !strike; i += 2 } else { buf.append("~~"); i += 2 }
                }
                (c == '*' || c == '_') && isEmphasisEdge(s, i) -> {
                    if (italic || s.indexOf(c, i + 1) > 0) { emit(); italic = !italic; i++ } else { buf.append(c); i++ }
                }
                c == '[' -> {
                    val m = linkRe.find(rest)
                    if (m != null) {
                        emit(); spans += Span(m.groupValues[1], bold, italic, strike = strike, link = m.groupValues[2]); i += m.value.length
                    } else { buf.append(c); i++ }
                }
                c == 'h' && (rest.startsWith("http://") || rest.startsWith("https://")) -> {
                    // No match: a bare scheme with no address behind it ("https://" at the end of a streamed chunk). Plain text, never a crash.
                    val url = autoLink.find(rest)?.value?.trimEnd('.', ',', ';', ':', '!', '?')
                    if (url == null) { buf.append(c); i++ }
                    else { emit(); spans += Span(url, bold, italic, strike = strike, link = url); i += url.length }
                }
                else -> { buf.append(c); i++ }
            }
        }
        emit()
        return spans.ifEmpty { listOf(Span("")) }
    }

    /** `_` inside a word (snake_case) is not emphasis; `*` next to whitespace on both sides is not either. */
    private fun isEmphasisEdge(s: String, i: Int): Boolean {
        val prev = s.getOrNull(i - 1)
        val next = s.getOrNull(i + 1)
        if (s[i] == '_' && prev != null && prev.isLetterOrDigit() && next != null && next.isLetterOrDigit()) return false
        if (next == null || next.isWhitespace()) return s[i] == '*' && prev != null && !prev.isWhitespace()
        return true
    }
}
