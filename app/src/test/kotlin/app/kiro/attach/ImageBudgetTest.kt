package app.kiro.attach

import app.kiro.i18n.text
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith
import app.kiro.protocol.OutgoingAttachment
import app.kiro.protocol.TOO_MANY_IMAGES
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.9.8: one JPEG budget per message (40 photos at 2048 px / q85 ran the 256 MB heap out), and no crash when it still does. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageBudgetTest {

    private val total = ImageBudget.TOTAL_BYTES.toLong()

    private fun draft(i: Int, mime: String = "image/jpeg") = DraftAttachment("id$i", "/tmp/x$i.jpg", "foto$i.jpg", mime)

    @Test
    fun oneImageKeepsFullSizeAndQuality() {
        val t = ImageBudget.target(1, 1, total)
        assertEquals(ImageBudget.MAX_EDGE, t.maxEdge)
        assertEquals(ImageBudget.MAX_QUALITY, t.quality)
    }

    @Test
    fun fiveImagesStillGetFullSize() {
        val t = ImageBudget.target(5, 5, total)
        assertEquals(1568, t.maxEdge)
        assertEquals(85, t.quality)
        assertEquals(2 * 1024 * 1024, t.maxBytes)
    }

    @Test
    fun fortyImagesShareTheBudgetBetweenTheFloorsAndTheCeiling() {
        val t = ImageBudget.target(40, 40, total)
        assertEquals(total / 40, t.maxBytes.toLong())
        assertTrue("edge ${t.maxEdge}", t.maxEdge in ImageBudget.MIN_EDGE until ImageBudget.MAX_EDGE)
        assertTrue("quality ${t.quality}", t.quality in ImageBudget.MIN_QUALITY until ImageBudget.MAX_QUALITY)
    }

    @Test
    fun edgeAndQualityNeverLeaveTheirRangeAndShrinkWithMoreImages() {
        var lastEdge = Int.MAX_VALUE
        var lastQ = Int.MAX_VALUE
        for (n in 1..40) {
            val t = ImageBudget.target(n, n, total)
            assertTrue(t.maxEdge in ImageBudget.MIN_EDGE..ImageBudget.MAX_EDGE)
            assertTrue(t.quality in ImageBudget.MIN_QUALITY..ImageBudget.MAX_QUALITY)
            assertTrue("edge must not grow with n=$n", t.maxEdge <= lastEdge)
            assertTrue("quality must not grow with n=$n", t.quality <= lastQ)
            lastEdge = t.maxEdge
            lastQ = t.quality
        }
        // Many more images than the budget can carry sit on the floor, never below it.
        val floor = ImageBudget.target(400, 400, total)
        assertEquals(ImageBudget.MIN_EDGE, floor.maxEdge)
        assertEquals(ImageBudget.MIN_QUALITY, floor.quality)
    }

    @Test
    fun theRetryBudgetIsSmallerAndLowersTheFloors() {
        val normal = ImageBudget.target(40, 40, ImageBudget.totalBytes(false))
        val retry = ImageBudget.target(40, 40, ImageBudget.totalBytes(true), relaxed = true)
        assertTrue(retry.maxBytes < normal.maxBytes)
        assertTrue(retry.maxEdge < normal.maxEdge && retry.quality < normal.quality)
        assertTrue(retry.maxEdge >= 768 && retry.quality >= 55)
    }

    @Test
    fun tenPhotosStayUnderTheTotalBudgetEvenWhenEachOneWouldLikeMore() = runTest {
        // A fake encoder that fills whatever it may take (a worst case: every photo is big and detailed).
        val seen = mutableListOf<ImageTarget>()
        val prep = OutgoingPreparer { d, t ->
            seen += t
            OutgoingAttachment.Image(d.displayName, "A".repeat(minOf(t.maxBytes, 3 * 1024 * 1024) / 3 * 4))
        }
        val r = prep.prepare((1..AttachmentPolicy.MAX_PHOTOS).map { draft(it) }) as Prepared.Ok
        assertEquals(10, r.items.size)
        val bytes = r.items.sumOf { ImageBudget.jpegBytes((it as OutgoingAttachment.Image).base64) }
        assertTrue("total $bytes", bytes <= total)
        // As base64 text this is the most the heap ever holds for the whole message.
        assertTrue(r.items.sumOf { (it as OutgoingAttachment.Image).base64.length.toLong() } < 14L * 1024 * 1024)
        assertTrue(seen.all { it.maxEdge in 1024..1568 && it.quality in 70..85 })
    }

    @Test
    fun everyPhotoOfAMessageLooksAlikeAndLeftoverBudgetOnlyRaisesTheCap() = runTest {
        val seen = mutableListOf<ImageTarget>()
        val prep = OutgoingPreparer { d, t ->
            seen += t
            OutgoingAttachment.Image(d.displayName, "A".repeat(40 * 1024 / 3 * 4)) // 40 KB each, far below the share
        }
        prep.prepare((1..10).map { draft(it) })
        assertEquals("same edge and quality for all", 1, seen.map { it.maxEdge to it.quality }.distinct().size)
        assertTrue("later images may take more: ${seen.first().maxBytes} -> ${seen.last().maxBytes}", seen.last().maxBytes > seen.first().maxBytes)
    }

    @Test
    fun filesAreNotImagesAndDoNotUseTheImageBudget() = runTest {
        val seen = mutableListOf<ImageTarget>()
        val prep = OutgoingPreparer { d, t ->
            seen += t
            if (d.isImage) OutgoingAttachment.Image(d.displayName, "QUJD") else OutgoingAttachment.File(d.displayName, "data:application/pdf;base64,QUJD")
        }
        prep.prepare(listOf(draft(1, "application/pdf"), draft(2), draft(3, "application/pdf")))
        // The one image counts alone: full size.
        assertEquals(1568, seen[1].maxEdge)
    }

    @Test
    fun outOfMemoryWhilePreparingTriesOnceMoreWithASmallerBudget() = runTest {
        val targets = mutableListOf<ImageTarget>()
        var calls = 0
        val prep = OutgoingPreparer { d, t ->
            targets += t
            if (calls++ == 5) throw OutOfMemoryError("Failed to allocate a 7694360 byte allocation")
            OutgoingAttachment.Image(d.displayName, "QUJD")
        }
        val r = prep.prepare((1..10).map { draft(it) })
        assertTrue(r is Prepared.Ok)
        assertEquals(5 + 1 + 10, calls) // five fine, the sixth fails, the second round does all ten
        val first = targets.first()
        val retry = targets[6]
        assertTrue(retry.maxBytes < first.maxBytes)
        assertTrue(retry.maxEdge < first.maxEdge)
    }

    @Test
    fun outOfMemoryTwiceIsAGermanMessageAndTheDraftStaysUntouched() = runTest {
        val drafts = (1..10).map { draft(it) }
        val before = drafts.toList()
        var calls = 0
        val prep = OutgoingPreparer { _, _ -> calls++; throw OutOfMemoryError("Failed to allocate") }
        val r = prep.prepare(drafts)
        assertEquals(Prepared.Failed(TOO_MANY_IMAGES.text()), r)
        assertEquals("Zu viele/zu große Bilder – bitte in zwei Nachrichten aufteilen", (r as Prepared.Failed).text)
        assertEquals("one try plus one retry, no more", 2, calls)
        assertEquals("the draft (and the files behind it) is not touched", before, drafts)
    }

    @Test
    fun anUnreadableImageIsTheOldMessageNotACrash() = runTest {
        val prep = OutgoingPreparer { _, _ -> throw IllegalStateException("Bild nicht lesbar") }
        assertEquals(Prepared.Failed(PrepareText.UNREADABLE), prep.prepare(listOf(draft(1))))
    }

    @Test
    fun moreThanTenPhotosInOneMessageAreRefusedBeforeAnythingIsReadAndTheDraftStays() = runTest {
        // Hermes takes at most 10 image attachments per prompt.submit (_ATTACHMENT_LIMIT); the picker, the document picker, a share and
        // several rounds of "add" can all get past 10 in one draft.
        val drafts = (1..11).map { draft(it) }
        val before = drafts.toList()
        var calls = 0
        val prep = OutgoingPreparer { d, _ -> calls++; OutgoingAttachment.Image(d.displayName, "QUJD") }
        val r = prep.prepare(drafts)
        assertEquals(Prepared.Failed(PrepareText.TOO_MANY_PHOTOS), r)
        assertEquals("Hermes nimmt höchstens 10 Fotos pro Nachricht – bitte aufteilen", (r as Prepared.Failed).text)
        assertEquals("nothing was encoded", 0, calls)
        assertEquals(before, drafts)
    }

    @Test
    fun exactlyTenPhotosAndAnyNumberOfFilesGoThrough() = runTest {
        val prep = OutgoingPreparer { d, _ ->
            if (d.isImage) OutgoingAttachment.Image(d.displayName, "QUJD") else OutgoingAttachment.File(d.displayName, "data:application/pdf;base64,QUJD")
        }
        val drafts = (1..10).map { draft(it) } + (11..16).map { draft(it, "application/pdf") }
        assertEquals(16, (prep.prepare(drafts) as Prepared.Ok).items.size)
    }
}
