package app.kiro.protocol

/**
 * Which models are the newest of their line (0.16). The server sends ids without release dates, so line and version are read from the
 * id: `claude-opus-5-6[1m]` is version 5.6 of "claude opus", `openai/gpt-6.2-sol` version 6.2 of "gpt sol". What cannot be read as a
 * version belongs to the line's name, so an unknown scheme gives a line of its own and nothing is hidden by mistake.
 */
object ModelLines {
    internal data class Parsed(
        val line: String,
        val version: List<Int>,
        /** `20b`, `a3b`: the same model in another size. */
        val size: String,
        /** Speed, price and context variants (`fast`, `free`, `900k`): the plain id is preferred. */
        val variants: Int,
        /** A date in the id (`20251001`, `1017`), 0 = none. */
        val date: Int,
    )

    private val VARIANTS = setOf(
        "preview", "exp", "experimental", "beta", "free", "fast", "flex", "batch", "tee", "us", "eu", "intl", "contributor", "highspeed",
        "ultraspeed", "priority", "extended", "cloud",
    )

    /** They say nothing about the model: `-latest` is an address, `[1m]` the normal form of the Claude ids. */
    private val NEUTRAL = setOf("latest", "1m")
    private val SIZE = Regex("[a-z]?\\d{1,5}(\\.\\d{1,3})?[bt]")
    private val CONTEXT = Regex("\\d{1,5}[km]")
    private val DATE = Regex("\\d{8}|\\d{6}|\\d{4}")
    private val OMNI = Regex("(\\d)o")
    private val NUMBER = Regex("([a-z]*)(\\d{1,3}(?:\\.\\d{1,3}){0,3})")
    private const val SEPARATORS = "-_:@()[]{} "
    private const val MAX_ID = 200

    internal fun parse(id: String): Parsed {
        if (id.length > MAX_ID) return Parsed("id:$id", emptyList(), "", 0, 0)
        val normalized = id.lowercase()
        val namespace = normalized.substringBeforeLast('/', "")
        val words = normalized.substringAfterLast('/').trimStart('~').split(*SEPARATORS.toCharArray()).filter { it.isNotEmpty() }
        val line = mutableListOf<String>()
        val version = mutableListOf<Int>()
        val sizes = mutableListOf<String>()
        var variants = 0
        var date = 0
        var afterVersion = false // the word before was the start of a version: a plain number continues it (5-6 = 5.6)
        for (w in words) {
            var isVersion = false
            val number = NUMBER.matchEntire(w)
            val omni = OMNI.matchEntire(w)
            when {
                w in NEUTRAL -> Unit
                w in VARIANTS || CONTEXT.matches(w) -> variants++
                SIZE.matches(w) -> sizes += w
                DATE.matches(w) -> date = maxOf(date, w.toInt())
                omni != null && version.isEmpty() -> version += omni.groupValues[1].toInt() // gpt-4o
                number != null && (version.isEmpty() || (afterVersion && version.size == 1 && w.all { it.isDigit() })) -> {
                    val name = number.groupValues[1]
                    if (name.isNotEmpty() && name != "v") line += name // kimi-k3.1, qwen3.8
                    number.groupValues[2].split('.').forEach { version += it.toInt() }
                    isVersion = true
                }
                else -> line += w
            }
            afterVersion = isVersion
        }
        // xAI writes 4.20 for what comes before 4.3.
        if (line.firstOrNull() == "grok" && version.size > 1 && version[1] == 20) version[1] = 2
        val key = if (line.isEmpty() || version.isEmpty()) "id:$normalized" else "line:$namespace/${line.joinToString(" ")}"
        return Parsed(key, version, sizes.joinToString(" "), variants, date)
    }

    private val byVersion = Comparator<List<Int>> { a, b ->
        for (i in 0 until maxOf(a.size, b.size)) {
            val c = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
            if (c != 0) return@Comparator c
        }
        0
    }

    /** The ids of [ids] that are the newest version of their line, in the order of [ids]. */
    fun newest(ids: List<String>): List<String> {
        val keep = HashSet<String>()
        for (sameLine in ids.map { it to parse(it) }.groupBy { it.second.line }.values) {
            val top = sameLine.map { it.second.version }.maxWith(byVersion)
            sameLine.filter { byVersion.compare(it.second.version, top) == 0 }.groupBy { it.second.size }.values.forEach { same ->
                // Without variant words before with them, without a date before the dated ones, otherwise the latest date.
                keep += same.minWith(compareBy({ it.second.variants }, { it.second.date != 0 }, { -it.second.date })).first
            }
        }
        return ids.filter { it in keep }
    }

    /** The one of [newest] that replaces [id]; null when none (or more than one size) is of the same line. */
    fun successor(id: String, newest: List<String>): String? {
        if (id in newest) return id
        val old = parse(id)
        val line = newest.map { it to parse(it) }.filter { it.second.line == old.line }
        return (line.singleOrNull() ?: line.singleOrNull { it.second.size == old.size })?.first
    }
}
