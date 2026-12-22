package app.kiro.data

import app.kiro.Draft
import app.kiro.attach.DraftAttachment
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

/** 0.14.3: composer drafts survive the end of the process, sealed, and go with the account. */
@OptIn(ExperimentalCoroutinesApi::class)
class DraftBookTest {
    private class FakeBox : SecureBox {
        var broken = false
        override fun seal(plain: String): String = Base64.getEncoder().encodeToString(plain.reversed().toByteArray())
        override fun open(blob: String): String? = if (broken) null else String(Base64.getDecoder().decode(blob)).reversed()
    }

    private lateinit var dir: File
    private val box = FakeBox()
    private val file get() = File(dir, "drafts.bin")

    @Before fun setUp() { dir = Files.createTempDirectory("drafts-test").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun storage() = EncryptedDraftStorage(file, box)

    @Test
    fun aDraftIsThereAgainInANewProcessAndTheFileIsSealed() = runTest {
        val staged = File(dir, "photo.jpg").apply { writeText("x") }
        val kept = DraftAttachment("a1", staged.path, "photo.jpg", "image/jpeg")
        val gone = DraftAttachment("a2", File(dir, "gone.pdf").path, "gone.pdf", "application/pdf")
        val first = DraftBook(storage())
        backgroundScope.launch { first.run() }
        runCurrent()
        first.of("default").value = Draft("Half a sentence", listOf(kept, gone))
        first.of("other").value = Draft("  ")
        advanceTimeBy(DraftBook.SETTLE_MS + 1); runCurrent()
        assertFalse("Half" in file.readText())

        val second = DraftBook(storage())
        backgroundScope.launch { second.run() }
        runCurrent()
        assertEquals("a file whose copy is gone is left out", Draft("Half a sentence", listOf(kept)), second.of("default").value)
        assertEquals(Draft(), second.of("other").value)
    }

    @Test
    fun whatWasSharedIntoTheAppWhileItStartedStaysBehindTheStoredDraft() = runTest {
        storage().save(mapOf("default" to Draft("stored")))
        val book = DraftBook(storage())
        book.of("default").update { it.copy(text = "shared") }
        backgroundScope.launch { book.run() }
        runCurrent()
        assertEquals("stored\nshared", book.of("default").value.text)
    }

    @Test
    fun aSentDraftAndASignOutLeaveNoFile() = runTest {
        val book = DraftBook(storage())
        backgroundScope.launch { book.run() }
        runCurrent()
        book.of("default").value = Draft("one")
        advanceTimeBy(DraftBook.SETTLE_MS + 1); runCurrent()
        assertTrue(file.exists())
        book.of("default").value = Draft()
        advanceTimeBy(DraftBook.SETTLE_MS + 1); runCurrent()
        assertFalse(file.exists())

        book.of("default").value = Draft("two")
        advanceTimeBy(DraftBook.SETTLE_MS + 1); runCurrent()
        book.clear()
        assertFalse(file.exists())
        assertEquals(Draft(), book.of("default").value)
    }

    @Test
    fun aRemovedServerNeverGetsItsFileBack() = runTest {
        val book = DraftBook(storage())
        backgroundScope.launch { book.run() }
        runCurrent()
        book.of("default").value = Draft("one")
        book.forget()
        book.of("default").value = Draft("late")
        advanceTimeBy(DraftBook.SETTLE_MS + 1); runCurrent()
        assertFalse(file.exists())
    }

    @Test
    fun anUnreadableFileLoadsAsEmpty() {
        storage().save(mapOf("default" to Draft("x")))
        box.broken = true
        assertTrue(storage().load().isEmpty())
        box.broken = false
        file.writeText(box.seal("no json"))
        assertTrue(storage().load().isEmpty())
    }
}
