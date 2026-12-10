package app.kiro.outbox

import app.kiro.protocol.verbatim
import app.kiro.data.SecureBox
import app.kiro.protocol.OutgoingAttachment
import app.kiro.protocol.QueueStatus
import app.kiro.protocol.QueuedAttachment
import app.kiro.protocol.QueuedMessage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

/** The queue on disk: encrypted list, encrypted files, nothing readable, nothing outside its folder. */
class OutboxStoreTest {
    /** Stand-in for the Keystore box: reversible, but the blob is not the plain text. */
    private class FakeBox : SecureBox {
        var broken = false
        override fun seal(plain: String) = "S1." + Base64.getEncoder().encodeToString(plain.reversed().toByteArray())
        override fun open(blob: String): String? =
            if (broken || !blob.startsWith("S1.")) null else String(Base64.getDecoder().decode(blob.removePrefix("S1."))).reversed()
    }

    private lateinit var dir: File
    private val box = FakeBox()

    @Before fun setUp() { dir = Files.createTempDirectory("outbox-test").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun msg(id: String, text: String, session: String? = "s1", files: List<QueuedAttachment> = emptyList(), status: QueueStatus = QueueStatus.WAITING, error: String? = null) =
        QueuedMessage(id, "default", session, text, files, 1_700_000_000_000, status, error?.let { verbatim(it) })

    @Test fun theQueueFileRoundTripsAndNeverHoldsPlainText() {
        val file = File(dir, "outbox.bin")
        val storage = EncryptedOutboxStorage(file, box)
        val items = listOf(
            msg("a", "Geheimer Text mit Umlauten äöü", files = listOf(QueuedAttachment("bild.jpg", true, "image/jpeg", "a/0.enc", "KEY"))),
            msg("b", "zweite", session = null, status = QueueStatus.ASK, error = "kaputt"),
        )
        storage.save(items)
        assertEquals(items, storage.load())
        assertFalse("text must not be readable in the file", file.readText().contains("Geheimer"))
        assertFalse(file.readText().contains("bild.jpg"))
    }

    @Test fun anEmptyQueueLeavesNoFile() {
        val file = File(dir, "outbox.bin")
        val storage = EncryptedOutboxStorage(file, box)
        storage.save(listOf(msg("a", "x")))
        assertTrue(file.exists())
        storage.save(emptyList())
        assertFalse(file.exists())
        assertEquals(emptyList<QueuedMessage>(), storage.load())
    }

    @Test fun anUnreadableOrDamagedFileIsAnEmptyQueueNotACrash() {
        val file = File(dir, "outbox.bin")
        val storage = EncryptedOutboxStorage(file, box)
        storage.save(listOf(msg("a", "x")))
        box.broken = true // key gone after a restore
        assertEquals(emptyList<QueuedMessage>(), storage.load())
        box.broken = false
        file.writeText("kein Blob")
        assertEquals(emptyList<QueuedMessage>(), storage.load())
        file.writeText(box.seal("{kaputt"))
        assertEquals(emptyList<QueuedMessage>(), storage.load())
    }

    @Test fun aSaveThatFailsDoesNotThrow() {
        val storage = EncryptedOutboxStorage(File(File(dir, "gibt-es-nicht"), "outbox.bin"), box)
        storage.save(listOf(msg("a", "x"))) // parent folder missing
    }

    private fun files() = EncryptedOutboxFiles(File(dir, "files"), box, File(dir, "staging"))

    @Test fun stashedFilesAreEncryptedAndComeBackExactly() = runBlocking {
        val f = files()
        val image = Base64.getEncoder().encodeToString("JPEGBYTES-GEHEIM".toByteArray())
        val doc = Base64.getEncoder().encodeToString("PDF-INHALT-GEHEIM".toByteArray())
        val stored = f.stash("m1", listOf(OutgoingAttachment.Image("foto.jpg", image), OutgoingAttachment.File("bericht.pdf", "data:application/pdf;base64,$doc")))
        assertEquals(listOf("foto.jpg", "bericht.pdf"), stored.map { it.displayName })
        assertEquals(listOf(true, false), stored.map { it.image })
        assertEquals("application/pdf", stored[1].mime)
        // on disk: not the plain bytes, not the base64 either
        val raw = File(File(dir, "files"), stored[0].path).readBytes()
        assertFalse(String(raw, Charsets.ISO_8859_1).contains("JPEGBYTES"))
        assertFalse(String(File(File(dir, "files"), stored[1].path).readBytes(), Charsets.ISO_8859_1).contains("PDF-INHALT"))
        // and back
        assertEquals(OutgoingAttachment.Image("foto.jpg", image), f.load(stored[0]))
        assertEquals(OutgoingAttachment.File("bericht.pdf", "data:application/pdf;base64,$doc"), f.load(stored[1]))
    }

    @Test fun everyFileHasItsOwnKey() = runBlocking {
        val f = files()
        val same = Base64.getEncoder().encodeToString("gleich".toByteArray())
        val stored = f.stash("m1", listOf(OutgoingAttachment.Image("a.jpg", same), OutgoingAttachment.Image("b.jpg", same)))
        assertTrue(stored[0].key != stored[1].key)
        assertFalse(File(File(dir, "files"), stored[0].path).readBytes().contentEquals(File(File(dir, "files"), stored[1].path).readBytes()))
    }

    @Test fun withoutTheKeyNothingCanBeRead() = runBlocking {
        val f = files()
        val stored = f.stash("m1", listOf(OutgoingAttachment.Image("a.jpg", Base64.getEncoder().encodeToString("x".toByteArray()))))
        box.broken = true
        try { f.load(stored.single()); fail("must not read") } catch (e: Exception) { /* expected */ }
    }

    @Test fun aTamperedFileIsRefused() = runBlocking {
        val f = files()
        val stored = f.stash("m1", listOf(OutgoingAttachment.Image("a.jpg", Base64.getEncoder().encodeToString("unverfaelscht".toByteArray()))))
        val file = File(File(dir, "files"), stored.single().path)
        val bytes = file.readBytes(); bytes[bytes.size - 1] = (bytes.last().toInt() xor 1).toByte(); file.writeBytes(bytes)
        try { f.load(stored.single()); fail("GCM tag must fail") } catch (e: Exception) { /* expected */ }
    }

    @Test fun aPathOutsideTheQueueFolderIsRefused() = runBlocking {
        val f = files()
        File(dir, "geheim.txt").writeText("nicht für die Warteschlange")
        try { f.load(QueuedAttachment("x", false, "text/plain", "../geheim.txt", box.seal("AAAA"))); fail("must refuse") } catch (e: IllegalArgumentException) { /* expected */ }
    }

    @Test fun deleteRemovesOneMessageAndDeleteAllEverything() = runBlocking {
        val f = files()
        val b64 = Base64.getEncoder().encodeToString("x".toByteArray())
        f.stash("m1", listOf(OutgoingAttachment.Image("a.jpg", b64)))
        f.stash("m2", listOf(OutgoingAttachment.Image("b.jpg", b64)))
        f.delete("m1")
        assertFalse(File(File(dir, "files"), "m1").exists())
        assertTrue(File(File(dir, "files"), "m2").exists())
        f.deleteAll()
        assertFalse(File(dir, "files").exists())
    }

    @Test fun editPutsAPlainCopyBackIntoTheStagingFolder() = runBlocking {
        val f = files()
        val b64 = Base64.getEncoder().encodeToString("INHALT".toByteArray())
        val stored = f.stash("m1", listOf(OutgoingAttachment.File("liste.txt", "data:text/plain;base64,$b64"))).single()
        val draft = f.restore(stored)
        assertEquals("liste.txt", draft.displayName)
        assertEquals("text/plain", draft.mime)
        assertArrayEquals("INHALT".toByteArray(), draft.file.readBytes())
        assertTrue(draft.file.absolutePath.startsWith(File(dir, "staging").absolutePath))
    }

    @Test fun aStashThatFailsLeavesNothingBehind() = runBlocking {
        val f = files()
        try {
            f.stash("m1", listOf(OutgoingAttachment.Image("a.jpg", Base64.getEncoder().encodeToString("ok".toByteArray())), OutgoingAttachment.Image("b.jpg", "***kein base64***")))
            fail("second file is not base64")
        } catch (e: Exception) { /* expected */ }
        assertFalse(File(File(dir, "files"), "m1").exists())
        assertNull(null)
    }
}
