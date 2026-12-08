package app.kiro.data

import app.kiro.attach.AttachmentPolicy
import app.kiro.protocol.SeenSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

/** 0.9.5: the remembered list rows on disk (sealed, metadata only), and the photo picker's limit. */
class SeenSessionsStorageTest {
    private class FakeBox : SecureBox {
        var broken = false
        override fun seal(plain: String) = "S1." + Base64.getEncoder().encodeToString(plain.reversed().toByteArray())
        override fun open(blob: String): String? =
            if (broken || !blob.startsWith("S1.")) null else String(Base64.getDecoder().decode(blob.removePrefix("S1."))).reversed()
    }

    private lateinit var dir: File
    private val box = FakeBox()

    @Before fun setUp() { dir = Files.createTempDirectory("seen-test").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private val rows = listOf(
        SeenSession("s1", "Urlaub planen", "local", 12.5, true, 1_700_000_000_000),
        SeenSession("s2", "Ohne Aktivität", null, null, false, 1_700_000_000_001),
    )

    @Test
    fun roundTripsPerProfileAndTheFileIsSealed() {
        val s = EncryptedSeenSessionStorage(dir, box)
        s.save("default", rows)
        s.save("other", rows.take(1))
        assertEquals(rows, s.load("default"))
        assertEquals(rows.take(1), s.load("other"))
        val raw = dir.listFiles()!!.first { it.name.startsWith("seen-default") }.readText()
        assertFalse("Urlaub" in raw) // not readable on the disk
    }

    @Test
    fun anUnreadableOrMissingFileLoadsAsEmptyAndNothingSavedDeletesTheFile() {
        val s = EncryptedSeenSessionStorage(dir, box)
        assertTrue(s.load("default").isEmpty())
        s.save("default", rows)
        box.broken = true
        assertTrue(s.load("default").isEmpty())
        box.broken = false
        s.save("default", emptyList())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun clearAllRemovesEverything() {
        val s = EncryptedSeenSessionStorage(dir, box)
        s.save("default", rows)
        s.clearAll()
        assertTrue(s.load("default").isEmpty())
    }

    @Test
    fun photoPickerAsksFor40ButNeverMoreThanTheSystemAllows() {
        assertEquals(40, AttachmentPolicy.photoPickerLimit(null)) // no system picker: the document picker takes any number
        assertEquals(40, AttachmentPolicy.photoPickerLimit(100))
        assertEquals(30, AttachmentPolicy.photoPickerLimit(30)) // AndroidX throws above the system's own limit
        assertEquals(2, AttachmentPolicy.photoPickerLimit(1)) // a multi-pick needs at least 2
    }
}
