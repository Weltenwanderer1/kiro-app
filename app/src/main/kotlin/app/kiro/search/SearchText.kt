package app.kiro.search

import java.text.Normalizer

/** A piece of text for the result list: [ranges] are the spots to highlight, relative to [text]. */
data class Snippet(val text: String, val ranges: List<IntRange>)

/**
 * Case- and umlaut-tolerant matching. Two foldings are tried and either may match:
 *  - strict: ä=ae, ö=oe, ü=ue, ß=ss ("fuer" finds "für", "Müller" is found by "mueller"),
 *  - loose: ä=a, ö=o, ü=u (a keyboard without umlauts: "fur" finds "für").
 * Other accents are dropped in both (é=e). Pure; no Android.
 */
object SearchText {
    private val MARKS = Regex("\\p{M}+")

    /** A folded text and, for every folded char, the index of the original char it came from. */
    class Folded(val text: String, val origin: IntArray)

    private fun foldChar(c: Char, loose: Boolean): String = when (c) {
        'ä', 'Ä' -> if (loose) "a" else "ae"
        'ö', 'Ö' -> if (loose) "o" else "oe"
        'ü', 'Ü' -> if (loose) "u" else "ue"
        'ß', 'ẞ' -> "ss"
        else -> {
            if (c.code < 128) c.lowercaseChar().toString()
            else Normalizer.normalize(c.toString(), Normalizer.Form.NFD).replace(MARKS, "").lowercase()
        }
    }

    fun fold(s: String, loose: Boolean): String {
        val b = StringBuilder(s.length + 8)
        for (c in s) b.append(foldChar(c, loose))
        return b.toString()
    }

    /** Like [fold], with the way back to the original positions (for the highlight). */
    fun foldWithMap(s: String, loose: Boolean): Folded {
        val b = StringBuilder(s.length + 8)
        val map = ArrayList<Int>(s.length + 8)
        for ((i, c) in s.withIndex()) {
            val f = foldChar(c, loose)
            for (ch in f) { b.append(ch); map.add(i) }
        }
        return Folded(b.toString(), map.toIntArray())
    }

    /** The words of a query (whitespace-separated); a result must contain every one of them. */
    fun tokens(query: String): List<String> = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct()

    /** Both foldings of a text, computed once (the search index keeps them). */
    class Doc(val raw: String) {
        val strict: String by lazy { fold(raw, loose = false) }
        val loose: String by lazy { fold(raw, loose = true) }
    }

    /** True when every token occurs in the text (each in either folding). Empty token list: false. */
    fun matches(doc: Doc, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return false
        return tokens.all { t -> doc.strict.contains(fold(t, false)) || doc.loose.contains(fold(t, true)) }
    }

    fun matches(text: String, tokens: List<String>): Boolean = matches(Doc(text), tokens)

    /** Where the tokens stand in the original text (merged, sorted). */
    fun ranges(text: String, tokens: List<String>): List<IntRange> {
        val found = ArrayList<IntRange>()
        for (loose in listOf(false, true)) {
            val f = foldWithMap(text, loose)
            for (t in tokens) {
                val needle = fold(t, loose)
                if (needle.isEmpty()) continue
                var from = 0
                while (true) {
                    val at = f.text.indexOf(needle, from)
                    if (at < 0) break
                    val start = f.origin[at]
                    val end = f.origin[at + needle.length - 1] + 1
                    found += start until end
                    from = at + 1
                }
            }
        }
        return merge(found)
    }

    private fun merge(ranges: List<IntRange>): List<IntRange> {
        val sorted = ranges.filter { !it.isEmpty() }.sortedBy { it.first }
        val out = ArrayList<IntRange>()
        for (r in sorted) {
            val last = out.lastOrNull()
            if (last != null && r.first <= last.last + 1) out[out.size - 1] = last.first..maxOf(last.last, r.last) else out += r
        }
        return out
    }

    /**
     * A short stretch of [text] around the first match, one line, with the matches marked. [max] is the length of the
     * stretch; the text is cut at word borders where there is one close by, and "…" shows what was left out.
     */
    fun snippet(text: String, tokens: List<String>, max: Int = 140): Snippet {
        val flat = text.replace(Regex("\\s+"), " ").trim()
        val hits = ranges(flat, tokens)
        if (flat.length <= max) return Snippet(flat, hits)
        val first = hits.firstOrNull()?.first ?: 0
        var start = (first - max / 4).coerceAtLeast(0)
        var end = (start + max).coerceAtMost(flat.length)
        start = (end - max).coerceAtLeast(0)
        if (start > 0) flat.lastIndexOf(' ', start + 12).takeIf { it in start..(start + 12) }?.let { start = it + 1 }
        if (end < flat.length) flat.indexOf(' ', end - 12).takeIf { it in (end - 12)..end }?.let { end = it }
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < flat.length) "…" else ""
        val body = flat.substring(start, end)
        val shifted = hits.mapNotNull { r ->
            val s = maxOf(r.first, start); val e = minOf(r.last, end - 1)
            if (s > e) null else (s - start + prefix.length)..(e - start + prefix.length)
        }
        return Snippet(prefix + body + suffix, shifted)
    }
}
