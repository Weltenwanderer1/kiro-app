package app.kiro.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What Android Auto reads aloud: clean spoken text, never Markdown, code or tables, and not too long. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CarTextTest {
    @Test fun `plain text stays as it is`() {
        assertEquals("Das Wetter morgen ist sonnig.", CarText.forNotification("Das Wetter morgen ist sonnig."))
    }

    @Test fun `nothing in, nothing out`() {
        assertEquals("", CarText.forNotification(null))
        assertEquals("", CarText.forNotification("  \n "))
    }

    @Test fun `markdown marks, links and emojis are gone and lines run together`() {
        val raw = "# Plan für heute\n\n**Wichtig:** Termin um 9 Uhr, siehe [Kalender](https://example.org/k).\n- Milch kaufen\n- Brot kaufen 🍞\n"
        val text = CarText.forNotification(raw)
        assertEquals("Plan für heute. Wichtig: Termin um 9 Uhr, siehe Kalender. Milch kaufen. Brot kaufen.", text)
        assertFalse(text.contains('*') || text.contains('#') || text.contains("http") || text.contains('\n'))
    }

    @Test fun `code blocks and tables are dropped and the car is told to look in the app`() {
        val raw = "Hier ist der Befehl:\n```bash\nrm -rf /tmp/x\n```\n| a | b |\n|---|---|\n| 1 | 2 |\nFertig."
        val text = CarText.forNotification(raw)
        assertEquals("Hier ist der Befehl: Fertig. ${CarText.CODE_IN_APP}", text)
        assertFalse(text.contains("rm -rf") || text.contains("|") || text.contains("```"))
    }

    @Test fun `an answer that is only code says so honestly`() {
        assertEquals(CarText.ONLY_CODE, CarText.forNotification("```kotlin\nval x = 1\n```"))
        assertEquals(CarText.ONLY_CODE, CarText.forNotification("| a | b |\n|---|---|\n| 1 | 2 |"))
    }

    @Test fun `a long answer is cut at a sentence end with a pointer to the app`() {
        val sentence = "Das ist ein ganz normaler Satz über das Wetter in Wien."
        val raw = List(30) { sentence }.joinToString(" ")
        val text = CarText.forNotification(raw)
        assertTrue("within the limit: ${text.length}", text.length <= CarText.MAX_CHARS)
        assertTrue(text.endsWith(CarText.REST_IN_APP))
        val spoken = text.removeSuffix(" " + CarText.REST_IN_APP)
        assertTrue("ends at a sentence end: …${spoken.takeLast(20)}", spoken.endsWith("Wien."))
        assertTrue(spoken.length > 300)
    }

    @Test fun `a long answer without sentence ends is cut at a word, not in the middle of one`() {
        val raw = List(200) { "wort$it" }.joinToString(" ")
        val text = CarText.forNotification(raw)
        assertTrue(text.length <= CarText.MAX_CHARS)
        val spoken = text.removeSuffix(" " + CarText.REST_IN_APP)
        assertTrue(spoken.endsWith("…"))
        assertTrue("whole word before the dots: $spoken", Regex("wort\\d+…$").containsMatchIn(spoken))
        val last = spoken.removeSuffix("…").substringAfterLast(' ')
        assertTrue("the last word is complete", raw.split(' ').contains(last))
    }

    @Test fun `a decimal point is no sentence end`() {
        val raw = "x".repeat(140) + " Es sind 3.5 Grad draußen und " + "y ".repeat(300)
        val text = CarText.forNotification(raw).removeSuffix(" " + CarText.REST_IN_APP)
        assertFalse("not cut at 3.", text.endsWith("3."))
    }

    @Test fun `a long answer with code keeps both notes inside the limit`() {
        val raw = "```\ncode\n```\n" + List(80) { "Satz Nummer $it ist hier." }.joinToString(" ")
        val text = CarText.forNotification(raw)
        assertTrue(text.length <= CarText.MAX_CHARS)
        assertTrue(text.contains(CarText.REST_IN_APP) && text.endsWith(CarText.CODE_IN_APP))
    }
}
