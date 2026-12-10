package app.kiro.attach

import app.kiro.i18n.text
import app.kiro.i18n.Lang
import app.kiro.R
import app.kiro.protocol.OutgoingAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** How one image is encoded: longest edge, JPEG quality, and the bytes it may take (the rest of the message budget shared out). */
data class ImageTarget(
    val maxEdge: Int,
    val quality: Int,
    /** The image should come out at most this big; quality, then edge, go down until it does (never below the floors). */
    val maxBytes: Int,
    val minQuality: Int,
    /** Hard floor for the edge when even the lowest quality is too big (noisy photos). */
    val minEdge: Int,
)

/**
 * 0.9.8: all images of one message share one JPEG budget instead of each getting a fixed size. 40 photos at 2048 px / q85 were
 * 40-120 MB of base64 strings in the heap at once (OutOfMemoryError at 256 MB). With a budget of 10 MB the same 40 photos are
 * about 6 MB, while a single photo keeps the full 1568 px / q85 (a document stays readable). Pure maths: unit-tested.
 */
object ImageBudget {
    const val TOTAL_BYTES = 10 * 1024 * 1024
    const val MAX_EDGE = 1568 // the vision model does not use more
    const val MIN_EDGE = 1024
    const val MAX_QUALITY = 85
    const val MIN_QUALITY = 70

    /** Allowance per image from which on an image gets the full size, and below which it gets the floor. */
    private const val FULL_AT = 700 * 1024
    private const val FLOOR_AT = 160 * 1024

    /** Second try after an OutOfMemoryError: a third of the budget and lower floors. */
    const val RETRY_DIVISOR = 3
    private const val RETRY_MAX_EDGE = 1024
    private const val RETRY_MIN_EDGE = 768
    private const val RETRY_MAX_QUALITY = 70
    private const val RETRY_MIN_QUALITY = 55
    private const val RETRY_FULL_AT = 200 * 1024
    private const val RETRY_FLOOR_AT = 60 * 1024

    private const val HARD_MIN_EDGE = 512
    private const val RETRY_HARD_MIN_EDGE = 384

    fun totalBytes(relaxed: Boolean): Long = if (relaxed) TOTAL_BYTES.toLong() / RETRY_DIVISOR else TOTAL_BYTES.toLong()

    /**
     * The target for the next image. Edge and quality come from the fair share of the whole message ([bytesLeft] is the budget
     * still unspent, [imagesLeft] the images still to do, this one included, [imagesTotal] all of them), so every photo of a message
     * looks alike. [ImageTarget.maxBytes] is the hard cap: what is left of the budget divided by the images left, so a photo that
     * comes out smaller than its share leaves more for the next ones, and the message never goes over the budget.
     */
    fun target(imagesTotal: Int, imagesLeft: Int, bytesLeft: Long, relaxed: Boolean = false): ImageTarget {
        val share = (totalBytes(relaxed) / imagesTotal.coerceAtLeast(1)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val cap = (bytesLeft.coerceAtLeast(0) / imagesLeft.coerceAtLeast(1)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val maxEdge = if (relaxed) RETRY_MAX_EDGE else MAX_EDGE
        val minEdge = if (relaxed) RETRY_MIN_EDGE else MIN_EDGE
        val maxQ = if (relaxed) RETRY_MAX_QUALITY else MAX_QUALITY
        val minQ = if (relaxed) RETRY_MIN_QUALITY else MIN_QUALITY
        val full = if (relaxed) RETRY_FULL_AT else FULL_AT
        val floor = if (relaxed) RETRY_FLOOR_AT else FLOOR_AT
        val t = ((share - floor).toDouble() / (full - floor)).coerceIn(0.0, 1.0)
        return ImageTarget(
            maxEdge = (minEdge + t * (maxEdge - minEdge)).toInt(),
            quality = (minQ + t * (maxQ - minQ)).toInt(),
            maxBytes = cap,
            minQuality = minQ,
            minEdge = if (relaxed) RETRY_HARD_MIN_EDGE else HARD_MIN_EDGE,
        )
    }

    /** Size of the JPEG behind a base64 string (what counts against the budget). */
    fun jpegBytes(base64: String): Long = base64.length.toLong() / 4 * 3
}

/** Result of preparing the attachments of one message. */
sealed interface Prepared {
    data class Ok(val items: List<OutgoingAttachment>) : Prepared

    /** Not prepared; [text] is the message for the user (chosen language). The draft stays as it was. */
    data class Failed(val text: String) : Prepared
}

object PrepareText {
    val TOO_BIG: String get() = app.kiro.protocol.TOO_MANY_IMAGES.text()
    val UNREADABLE: String get() = Lang.s(R.string.attach_prepare_failed)
    val TOO_MANY_PHOTOS: String get() = Lang.s(R.string.attach_too_many_photos, AttachmentPolicy.MAX_PHOTOS)
}

/**
 * Turns the draft attachments of a message into what goes over the wire: one after the other (never two bitmaps or two
 * encodings at once), images against the shared budget. An OutOfMemoryError (an Error, not an Exception: `catch (e: Exception)`
 * lets it through) is caught here: one more try with a third of the budget, then [PrepareText.TOO_BIG].
 */
class OutgoingPreparer(private val make: suspend (DraftAttachment, ImageTarget) -> OutgoingAttachment) {
    suspend fun prepare(drafts: List<DraftAttachment>): Prepared = withContext(Dispatchers.IO) {
        // Every way into a message (picker, document picker, share, several rounds) ends here: count the images the server takes, nothing is sent above the limit.
        if (drafts.count { it.isImage } > AttachmentPolicy.MAX_PHOTOS) return@withContext Prepared.Failed(PrepareText.TOO_MANY_PHOTOS)
        for (relaxed in listOf(false, true)) {
            try {
                return@withContext Prepared.Ok(run(drafts, relaxed))
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                // Everything of the failed round is garbage now; the next one starts with a smaller budget.
                continue
            } catch (e: Exception) {
                return@withContext Prepared.Failed(PrepareText.UNREADABLE)
            }
        }
        Prepared.Failed(PrepareText.TOO_BIG)
    }

    private suspend fun run(drafts: List<DraftAttachment>, relaxed: Boolean): List<OutgoingAttachment> {
        val imagesTotal = drafts.count { it.isImage }
        var imagesLeft = imagesTotal
        var bytesLeft = ImageBudget.totalBytes(relaxed)
        val out = ArrayList<OutgoingAttachment>(drafts.size)
        for (d in drafts) {
            val a = make(d, ImageBudget.target(imagesTotal, imagesLeft, bytesLeft, relaxed))
            if (d.isImage) {
                imagesLeft--
                (a as? OutgoingAttachment.Image)?.let { bytesLeft -= ImageBudget.jpegBytes(it.base64) }
            }
            out += a
        }
        return out
    }
}
