package app.kiro.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaParserTest {
    @Test
    fun recordedMediaReplyIsSplitIntoTextAndFile() {
        val complete = Fixtures.events("08_media_out").last { it.type == "message.complete" }
        val p = MediaParser.parse(complete.payload.str("text")!!)
        assertEquals("bitte sehr", p.text)
        assertEquals(1, p.media.size)
        assertEquals(MediaKind.OTHER, p.media[0].kind) // .txt
        assertTrue(p.media[0].path.startsWith("/"))
        assertTrue(p.media[0].fileName.startsWith("kiro-media-"))
    }

    @Test
    fun kindsFollowTheExtension() {
        val p = MediaParser.parse(
            "MEDIA:/a/Bild.PNG\nMEDIA:/a/app.apk\nMEDIA:/a/r.pdf\nMEDIA:/a/s.opus\nMEDIA:/a/v.mp4\nMEDIA:/a/x.zip",
        )
        assertEquals(
            listOf(MediaKind.IMAGE, MediaKind.APK, MediaKind.PDF, MediaKind.AUDIO, MediaKind.VIDEO, MediaKind.OTHER),
            p.media.map { it.kind },
        )
        assertEquals("", p.text)
    }

    @Test
    fun pathsWithSpacesQuotesAndDuplicates() {
        val p = MediaParser.parse("Fertig!\n\nMEDIA:\"/home/x/mein bild.jpg\"\nMEDIA:`/home/x/mein bild.jpg`\n\nSonst nichts.")
        assertEquals(listOf("/home/x/mein bild.jpg"), p.media.map { it.path })
        assertEquals("Fertig!\n\nSonst nichts.", p.text)
    }

    @Test
    fun onlyLineStartsCountAndCodeFencesAreLeftAlone() {
        val text = "Das Schlüsselwort MEDIA:/nicht/hier kommt mitten im Satz.\n```\nMEDIA:/in/codeblock.png\n```"
        val p = MediaParser.parse(text)
        assertTrue(p.media.isEmpty())
        assertEquals(text, p.text)
    }

    @Test
    fun relativePathsAreIgnored() {
        val p = MediaParser.parse("MEDIA:relative/file.png")
        assertTrue(p.media.isEmpty())
    }

    @Test
    fun plainTextIsUntouched() {
        val p = MediaParser.parse("Hallo\n\n\nWelt")
        assertEquals("Hallo\n\n\nWelt", p.text)
    }
}
