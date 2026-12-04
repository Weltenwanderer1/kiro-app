package app.kiro.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the voice reads aloud: the text filter and the sentence streaming out of deltas. */
class SpeechTextTest {

    @Test
    fun plainSentencesPassThrough() {
        assertEquals("Servus Günther. Wie geht es dir?", SpeechText.clean("Servus Günther. Wie geht es dir?"))
    }

    @Test
    fun markdownEmphasisHeadingsBulletsAndQuotesLoseTheirMarks() {
        val out = SpeechText.clean("# Titel\n**Wichtig:** das ist `code` und _kursiv_.\n- Äpfel\n* Birnen\n> Zitat hier\n")
        assertEquals("Titel.\nWichtig: das ist code und kursiv.\nÄpfel.\nBirnen.\nZitat hier.", out)
    }

    @Test
    fun snakeCaseKeepsItsUnderscoresInsideWords() {
        assertEquals("Die Datei mein_script heißt so.", SpeechText.clean("Die Datei mein_script heißt so."))
    }

    @Test
    fun codeBlocksAreDroppedCompletely() {
        val out = SpeechText.clean("Hier der Aufruf:\n```bash\nrm -rf /tmp/x\necho hallo\n```\nDanach ist alles gut.")
        assertEquals("Hier der Aufruf:\nDanach ist alles gut.", out)
        assertFalse(out.contains("rm -rf"))
    }

    @Test
    fun tildeFencesWorkToo() {
        assertEquals("Davor.\nDanach.", SpeechText.clean("Davor.\n~~~\nx = 1\n~~~\nDanach."))
    }

    @Test
    fun mediaLinesAndTablesAndRulesAreDropped() {
        val out = SpeechText.clean("Fertig.\nMEDIA:/home/gsus/out/bild.png\n| a | b |\n|---|---|\n| 1 | 2 |\n---\nSchau es dir an.")
        assertEquals("Fertig.\nSchau es dir an.", out)
    }

    @Test
    fun urlsAreDroppedAndLinksKeepTheirText() {
        assertEquals("Mehr dazu hier und im Netz.", SpeechText.clean("Mehr dazu [hier](https://example.at/a?b=1) und https://example.com/x im Netz."))
        assertEquals("Das Bild.", SpeechText.clean("Das ![Logo](https://x.at/l.png) Bild."))
    }

    @Test
    fun emojisAreLeftOut() {
        assertEquals("Super gemacht!", SpeechText.clean("Super gemacht! 🎉👍"))
        assertEquals("Fertig.", SpeechText.clean("✅ Fertig."))
    }

    @Test
    fun linesWithoutPunctuationGetAPauseSoListsDoNotRunTogether() {
        assertEquals("Eins.\nZwei.", SpeechText.clean("- Eins\n- Zwei"))
    }

    // ---- streaming ---------------------------------------------------------------------------------------------------------

    private fun stream(vararg deltas: String): List<String> {
        val f = SpeechTextFilter()
        val out = deltas.map { f.feed(it) }.toMutableList()
        out += f.finish()
        return out
    }

    @Test
    fun deltasAreReleasedAsWholeSentences() {
        val parts = stream("Ich bin Ki", "ro, dein Assis", "tent. Was kann ich ", "für dich tun? Sag", "e es mir.")
        assertEquals(listOf("", "", "Ich bin Kiro, dein Assistent. ", "Was kann ich für dich tun? ", "", "Sage es mir.\n"), parts)
    }

    @Test
    fun theFirstSentenceCanBeSpokenBeforeTheAnswerIsOver() {
        val f = SpeechTextFilter()
        assertEquals("", f.feed("Klar, das mache ich"))
        assertEquals("Klar, das mache ich gleich. ", f.feed(" gleich. Zuerst muss ich"))
        assertEquals("", f.feed(" nachsehen"))
        assertEquals("Zuerst muss ich nachsehen.\n", f.finish())
    }

    @Test
    fun aFenceThatArrivesInPiecesNeverLeaks() {
        val f = SpeechTextFilter()
        val sb = StringBuilder()
        listOf("Vorher.\n``", "`py\nprint(", "'hallo. du')\n`", "``\nNachher ist es ", "gut.").forEach { sb.append(f.feed(it)) }
        sb.append(f.finish())
        val text = sb.toString()
        assertTrue(text, text.contains("Vorher."))
        assertTrue(text, text.contains("Nachher ist es gut."))
        assertFalse(text, text.contains("print"))
        assertFalse(text, text.contains("hallo"))
    }

    @Test
    fun aMediaLineThatArrivesInPiecesNeverLeaks() {
        val f = SpeechTextFilter()
        val sb = StringBuilder()
        listOf("Hier ist es.\nME", "DIA:/home/x/a", ".png\nFertig.").forEach { sb.append(f.feed(it)) }
        sb.append(f.finish())
        assertEquals("Hier ist es.\nFertig.\n", sb.toString())
    }

    @Test
    fun aLinkIsNotSplitInTheMiddle() {
        val f = SpeechTextFilter()
        val sb = StringBuilder()
        listOf("Siehe [die Doku. Sie ist gut](https://", "docs.example.at/x). Danach geht es weiter.").forEach { sb.append(f.feed(it)) }
        sb.append(f.finish())
        assertEquals("Siehe die Doku. Sie ist gut. Danach geht es weiter.\n", sb.toString().replace(" .", "."))
    }

    @Test
    fun idleFlushReleasesAFinishedSentenceButNotAHalfOne() {
        val f = SpeechTextFilter()
        assertEquals("", f.feed("Ich schaue kurz nach."))
        assertEquals("Ich schaue kurz nach. ", f.flushIdle())
        assertEquals("", f.feed("Und dann"))
        assertEquals("", f.flushIdle())
        assertEquals("Und dann weiter.\n", f.feed(" weiter.\n"))
    }

    @Test
    fun finishResetsSoTheNextBubbleStartsClean() {
        val f = SpeechTextFilter()
        f.feed("```\nnie fertig")
        assertEquals("", f.finish())
        assertEquals("Neu.\n", f.feed("Neu.\n"))
    }

    @Test
    fun decimalsAndAbbreviationsDoNotSwallowText() {
        val out = SpeechText.clean("Pi ist 3.14 und das kostet 2,50 Euro, z. B. beim Bäcker.")
        assertEquals("Pi ist 3.14 und das kostet 2,50 Euro, z. B. beim Bäcker.", out)
    }
}
