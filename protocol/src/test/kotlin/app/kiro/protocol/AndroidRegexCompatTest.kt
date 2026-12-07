package app.kiro.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The JVM tests run java.util.regex, the phone runs Android's ICU engine. ICU rejects some JVM-only regex flags at
 * runtime, and in a static initialiser that crashes the whole app (0.8.2–0.9.2: `Regex("(?U)\\s+")` in SessionBrowser).
 * The unit tests cannot see that, so this guard forbids the JVM-only flags in all production sources.
 */
class AndroidRegexCompatTest {

    private val forbidden = listOf("(?U)", "(?u)", "UNICODE_CHARACTER_CLASS", "UNICODE_CASE", "CANON_EQ")

    private fun sourceRoots(): List<File> {
        val here = File("").absoluteFile
        val root = if (File(here, "protocol").isDirectory) here else here.parentFile
        return listOf(File(root, "protocol/src/main"), File(root, "app/src/main")).filter { it.isDirectory }
    }

    @Test
    fun noJvmOnlyRegexFlagsInProductionCode() {
        val roots = sourceRoots()
        assertEquals("both source roots found", 2, roots.size)
        val hits = roots.flatMap { r -> r.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .flatMap { f -> f.readLines().mapIndexedNotNull { i, line -> if (forbidden.any { it in line } && !line.trimStart().startsWith("//")) "${f.name}:${i + 1}: ${line.trim()}" else null } }
        assertTrue("JVM-only regex flags crash on Android (ICU):\n" + hits.joinToString("\n"), hits.isEmpty())
    }

    @Test
    fun titleWhitespaceStillCollapsesUnicodeSpaces() {
        assertEquals("a b c d", SessionBrowser.normalizeTitle("a\u00a0b\u2003c\u202f\u3000d"))
        assertEquals("x y", SessionBrowser.normalizeTitle(" x \t\n y "))
    }
}
