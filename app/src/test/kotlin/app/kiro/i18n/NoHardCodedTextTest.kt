package app.kiro.i18n

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 0.9.12 source check: what the user reads comes from string resources, never from a literal in the code. This looks for
 * string literals handed straight to the places that show text: `Text("...")`, `contentDescription = "..."`,
 * `setContentTitle/setContentText("...")` (notifications) and `showSnackbar("...")`.
 *
 * A literal passes when it holds no words after the `$name` / `${expr}` templates and format specifiers are removed (an emoji,
 * a bullet, a number), or when its words are on [ALLOWED]. Nothing else: new texts go to the `res/values` folders and are read with
 * `stringResource` / `Lang.s`.
 */
class NoHardCodedTextTest {
    /**
     * The documented exceptions: names that are not translated, and units.
     * - `Kiro`, `Hey Kiro`: the product name and the wake phrase (the keyword is not translated, see the spec).
     * - `SHA-256`: a technical label next to a hash.
     * - `s`: the seconds unit in `"%.1f s"`.
     */
    private val ALLOWED = setOf("Kiro", "Hey Kiro", "SHA-256", "s")

    private val main: File = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }

    private val sinks = listOf(
        Regex("""\bText\(\s*(?:text\s*=\s*)?("(?:[^"\\]|\\.)*")"""),
        Regex("""\bcontentDescription\s*=\s*("(?:[^"\\]|\\.)*")"""),
        Regex("""\bsetContent(?:Title|Text)\(\s*("(?:[^"\\]|\\.)*")"""),
        Regex("""\bshowSnackbar\(\s*(?:message\s*=\s*)?("(?:[^"\\]|\\.)*")"""),
    )

    /** The words of a literal: templates, format specifiers and everything that is not a letter removed. */
    private fun words(literal: String): String {
        val inner = literal.substring(1, literal.length - 1)
            .replace(Regex("""\$\{[^}]*}"""), " ")
            .replace(Regex("""\$[A-Za-z_][A-Za-z_0-9]*"""), " ")
            .replace(Regex("""%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z]"""), " ")
        return inner.replace(Regex("""[^\p{L}\p{N}\- ]"""), " ").replace(Regex("""\s+"""), " ").trim()
            .let { s -> if (s.none { it.isLetter() }) "" else s }
    }

    @Test fun `no literal text goes straight to the screen, a notification or a snackbar`() {
        val hits = mutableListOf<String>()
        main.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            val src = f.readText()
            for (rx in sinks) for (m in rx.findAll(src)) {
                val w = words(m.groupValues[1])
                if (w.isNotEmpty() && w !in ALLOWED) {
                    val line = src.substring(0, m.range.first).count { it == '\n' } + 1
                    hits += "${f.relativeTo(main)}:$line ${m.value.take(80)}"
                }
            }
        }
        assertTrue("hard-coded user text (move it to the res/values folders or document it in ALLOWED):\n" + hits.joinToString("\n"), hits.isEmpty())
    }

    @Test fun `the detector itself sees a literal and lets names and numbers through`() {
        assertTrue(words("\"Senden fehlgeschlagen\"").isNotEmpty())
        assertTrue(words("\"Sending failed: \$reason\"").isNotEmpty())
        assertTrue(words("\"\$count / \${max}\"").isEmpty())
        assertTrue(words("\"• \$t\"").isEmpty())
        assertTrue(words("\"📎 \$name\"").isEmpty())
        assertTrue(words("\"%.1f s\"") in ALLOWED)
        assertTrue(sinks.any { it.containsMatchIn("Text(\"Hallo\")") })
        assertTrue(sinks.any { it.containsMatchIn("Text(\n    text = \"Hallo\",") })
        assertTrue(sinks.any { it.containsMatchIn("contentDescription = \"Schließen\"") })
        assertTrue(sinks.any { it.containsMatchIn(".setContentTitle(\"Kiro antwortet\")") })
        assertTrue(sinks.any { it.containsMatchIn("snackbar.showSnackbar(\"Fertig\")") })
    }
}
