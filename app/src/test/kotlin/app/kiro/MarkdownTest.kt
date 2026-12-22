package app.kiro

import app.kiro.markdown.Align
import app.kiro.markdown.Block
import app.kiro.markdown.Markdown
import app.kiro.markdown.Span
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTest {
    @Test
    fun headingsParagraphsAndLists() {
        val b = Markdown.parse("# Titel\n\nText mit **fett**.\n\n- eins\n  - zwei\n1. erst\n2) dann")
        assertEquals(Block.Heading(1, listOf(Span("Titel"))), b[0])
        assertTrue(b[1] is Block.Paragraph)
        val items = b.filterIsInstance<Block.ListItem>()
        assertEquals(listOf("•", "•", "1.", "2."), items.map { it.marker })
        assertEquals(listOf(0, 1, 0, 0), items.map { it.depth })
    }

    @Test
    fun fencedCodeKeepsContentVerbatim() {
        val b = Markdown.parse("Vorher\n```kotlin\nfun a() {\n  // **kein fett**\n}\n```\nNachher")
        val code = b.filterIsInstance<Block.Code>().single()
        assertEquals("kotlin", code.lang)
        assertEquals("fun a() {\n  // **kein fett**\n}", code.text)
        assertTrue(code.closed)
        assertEquals(3, b.size)
    }

    @Test
    fun unclosedFenceWhileStreamingRunsToTheEnd() {
        val code = Markdown.parse("```py\nprint(1)\nprint(2)").filterIsInstance<Block.Code>().single()
        assertFalse(code.closed)
        assertEquals("print(1)\nprint(2)", code.text)
    }

    @Test
    fun tablesWithAlignment() {
        val t = Markdown.parse("| Name | Preis |\n|:--|--:|\n| Brot | 3,50 |\n| Milch | 1,10 |\n\nDanach").filterIsInstance<Block.Table>().single()
        assertEquals(2, t.header.size)
        assertEquals(listOf(Align.START, Align.END), t.aligns)
        assertEquals(2, t.rows.size)
        assertEquals("Milch", t.rows[1][0].single().text)
    }

    @Test
    fun aPipeInTextWithoutSeparatorIsNotATable() {
        val b = Markdown.parse("a | b\nc | d")
        assertTrue(b.single() is Block.Paragraph)
    }

    /** 0.14.3: a stream can stop right after the scheme; this used to crash the whole app (NullPointerException while drawing). */
    @Test
    fun aSchemeWithoutAnAddressIsPlainText() {
        for (s in listOf("https://", "Siehe https://", "http:// davor", "(https://)", "[x](https://", "`https://", "a https://\nb", "https://<x>")) {
            Markdown.parse(s)
            assertTrue(s, Markdown.inline(s).none { it.link != null })
        }
        assertEquals("Siehe https://", Markdown.inline("Siehe https://").joinToString("") { it.text })
        assertEquals("https://x.y", Markdown.inline("https:// und https://x.y.").single { it.link != null }.link)
    }

    @Test
    fun everyPrefixOfAStreamedAnswerParses() {
        val full = "# T\n\nText **fett** *k* `c` ~~s~~ [l](https://a.b/c) https://d.e/f?g=h, (http://i.j)\n\n| a | b |\n|:--|--:|\n| https://k.l | `m` |\n\n```kt\nval x = 1\n```\n> Zitat\n1. eins\n---\n\\*"
        for (n in 0..full.length) Markdown.parse(full.substring(0, n))
    }

    @Test
    fun inlineStyles() {
        val s = Markdown.inline("a **b** *c* `d` ~~e~~ [f](http://x.y/z) g")
        assertEquals(listOf("a ", "b", " ", "c", " ", "d", " ", "e", " ", "f", " g"), s.map { it.text })
        assertTrue(s[1].bold)
        assertTrue(s[3].italic)
        assertTrue(s[5].code)
        assertTrue(s[7].strike)
        assertEquals("http://x.y/z", s[9].link)
    }

    @Test
    fun unmatchedMarkersStayLiteral() {
        assertEquals("2 * 3 = 6 und snake_case_name", Markdown.inline("2 * 3 = 6 und snake_case_name").joinToString("") { it.text })
        assertEquals("**offen", Markdown.inline("**offen").joinToString("") { it.text })
    }

    @Test
    fun bareUrlsBecomeLinksWithoutTrailingPunctuation() {
        val s = Markdown.inline("Siehe https://example.com/a?b=1, danke.")
        val link = s.single { it.link != null }
        assertEquals("https://example.com/a?b=1", link.link)
    }

    @Test
    fun escapesAndQuotes() {
        assertEquals("*kein* Stern", Markdown.inline("\\*kein\\* Stern").joinToString("") { it.text })
        val q = Markdown.parse("> zitiert **stark**").single() as Block.Quote
        assertTrue(q.spans.any { it.bold })
    }

    @Test
    fun rulesAndEmptyInput() {
        assertEquals(listOf(Block.Rule), Markdown.parse("---"))
        assertTrue(Markdown.parse("").isEmpty())
    }

    @Test
    fun aRealisticAnswerParsesWithoutLosingText() {
        val src = """
            ## Zusammenfassung
            Drei Punkte:
            - **Preis**: 12 €
            - Zustand: `neu`

            | Artikel | Preis |
            |---|---|
            | Lampe | 12 |

            ```bash
            echo hallo
            ```
        """.trimIndent()
        val b = Markdown.parse(src)
        assertEquals(listOf("Heading", "Paragraph", "ListItem", "ListItem", "Table", "Code"), b.map { it::class.simpleName })
    }
}
