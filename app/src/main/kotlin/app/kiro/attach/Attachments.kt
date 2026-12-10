package app.kiro.attach

import app.kiro.i18n.Lang
import app.kiro.R
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.exifinterface.media.ExifInterface
import app.kiro.protocol.OutgoingAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** A file the user attached but has not sent yet. Always a private copy in the cache, so the source can vanish. */
data class DraftAttachment(val id: String, val path: String, val displayName: String, val mime: String) {
    val isImage: Boolean get() = AttachmentPolicy.isInlineImage(mime)
    val file: File get() = File(path)
}

/** The message is worded for the person (chosen language): the screens show it as it is. */
class AttachmentTooLarge(val limitBytes: Long) : Exception(Lang.s(R.string.attach_too_large, (limitBytes / (1024 * 1024)).toInt()))

/** Size and type rules, separate from Android so they are unit-tested. */
object AttachmentPolicy {
    const val MAX_FILE_BYTES = 15L * 1024 * 1024
    // Image size and quality: see [ImageBudget] (one budget per message since 0.9.8).

    /**
     * Photos per message. The limit comes from the server: Hermes' `gateway/session_ingress_media.py` has `_ATTACHMENT_LIMIT = 10`
     * (fixed in code, not configurable); more makes `prompt.submit` fail with `invalid_params`. 0.9.5 had 40, which never went through.
     */
    const val MAX_PHOTOS = 10

    /**
     * How many photos the picker may be asked for: [MAX_PHOTOS], but never more than the system's own limit ([systemMax], from
     * `MediaStore.getPickImagesMaxLimit()`; null = no system photo picker, the document picker takes any number). AndroidX throws for
     * more than the system allows, and a multi-pick needs at least 2.
     */
    fun photoPickerLimit(systemMax: Int?): Int = minOf(MAX_PHOTOS, systemMax ?: MAX_PHOTOS).coerceAtLeast(2)

    /** The system photo picker's limit, or null where there is none (Android < 11, or 11/12 without the picker extension). */
    fun systemPhotoPickerMax(): Int? {
        val has = android.os.Build.VERSION.SDK_INT >= 33 ||
            (android.os.Build.VERSION.SDK_INT >= 30 && android.os.ext.SdkExtensions.getExtensionVersion(android.os.Build.VERSION_CODES.R) >= 2)
        return if (has) runCatching { android.provider.MediaStore.getPickImagesMaxLimit() }.getOrNull() else null
    }

    /** Only formats a vision model reads and the gateway's `image.attach_bytes` takes go the image route. */
    fun isInlineImage(mime: String): Boolean = mime.lowercase() in setOf("image/jpeg", "image/jpg", "image/png", "image/webp")

    /** Power-of-two `inSampleSize` that brings the longer edge to at most [maxEdge] while staying >= it. */
    fun sampleSize(width: Int, height: Int, maxEdge: Int = ImageBudget.MAX_EDGE): Int {
        var sample = 1
        var edge = maxOf(width, height)
        while (edge / 2 >= maxEdge) {
            edge /= 2
            sample *= 2
        }
        return sample
    }

    /** Final scale factor after sampling (1.0 = no further scaling). */
    fun scaleFor(width: Int, height: Int, maxEdge: Int = ImageBudget.MAX_EDGE): Float {
        val edge = maxOf(width, height)
        return if (edge <= maxEdge) 1f else maxEdge.toFloat() / edge
    }

    fun safeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().ifBlank { "datei" }.take(120)

    fun mimeFromName(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
}

class AttachmentReader(private val context: Context) {
    private val outDir get() = File(context.cacheDir, "outgoing").apply { mkdirs() }

    /** Copies a picked/shared Uri into the cache (size-checked) so it can be sent later. */
    suspend fun stage(uri: Uri, nameHint: String? = null, mimeHint: String? = null): DraftAttachment = withContext(Dispatchers.IO) {
        // Only content:// (the picker/share grant). file:// would let another app point us at our own private files.
        require(uri.scheme == "content") { "Nur content://-Dateien werden angenommen" }
        val resolver = context.contentResolver
        var name = nameHint
        var size = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                if (name == null) name = c.getString(0)
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        if (size > AttachmentPolicy.MAX_FILE_BYTES) throw AttachmentTooLarge(AttachmentPolicy.MAX_FILE_BYTES)
        val clean = AttachmentPolicy.safeFileName(name ?: uri.lastPathSegment ?: "datei")
        val dir = File(outDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val target = File(dir, clean)
        resolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > AttachmentPolicy.MAX_FILE_BYTES) {
                        target.delete()
                        throw AttachmentTooLarge(AttachmentPolicy.MAX_FILE_BYTES)
                    }
                    out.write(buf, 0, n)
                }
            }
        } ?: throw IllegalStateException("Datei nicht lesbar")
        val mime = mimeHint?.takeIf { it.isNotBlank() && it != "*/*" } ?: resolver.getType(uri) ?: AttachmentPolicy.mimeFromName(clean)
        DraftAttachment(UUID.randomUUID().toString(), target.absolutePath, clean, mime)
    }

    /** Stages an already-local file (a camera shot) without copying it again. */
    fun adopt(file: File, mime: String): DraftAttachment =
        DraftAttachment(UUID.randomUUID().toString(), file.absolutePath, file.name, mime)

    /**
     * Prepares all attachments of one message for the wire: images one after the other against the shared budget, an
     * OutOfMemoryError caught (one retry with a smaller budget). Runs off the main thread; the drafts stay untouched.
     */
    suspend fun prepare(drafts: List<DraftAttachment>): Prepared = OutgoingPreparer(::toOutgoing).prepare(drafts)

    /** Reads, downscales (images, to [target]) and base64-encodes for the wire. Runs off the main thread. */
    suspend fun toOutgoing(d: DraftAttachment, target: ImageTarget = ImageBudget.target(1, 1, ImageBudget.TOTAL_BYTES.toLong())): OutgoingAttachment =
        withContext(Dispatchers.IO) {
            if (d.isImage) {
                val jpeg = downscaleToJpeg(d.file, target)
                val name = d.displayName.substringBeforeLast('.') + ".jpg"
                OutgoingAttachment.Image(name, Base64.encodeToString(jpeg, Base64.NO_WRAP))
            } else {
                val b64 = Base64.encodeToString(d.file.readBytes(), Base64.NO_WRAP)
                OutgoingAttachment.File(d.displayName, "data:${d.mime};base64,$b64")
            }
        }

    /**
     * Decodes at the smallest sample size that still covers [ImageTarget.maxEdge], turns/scales in one step, and encodes. One
     * bitmap (two while scaling) is alive at a time, each recycled at once; the result is a few hundred KB.
     */
    private fun downscaleToJpeg(file: File, target: ImageTarget): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val opts = BitmapFactory.Options().apply { inSampleSize = AttachmentPolicy.sampleSize(bounds.outWidth, bounds.outHeight, target.maxEdge) }
        var bmp = BitmapFactory.decodeFile(file.path, opts) ?: throw IllegalStateException("Bild nicht lesbar")
        try {
            var rotation = runCatching {
                when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }.getOrDefault(0f)
            var edge = target.maxEdge
            var quality = target.quality
            while (true) {
                val scale = AttachmentPolicy.scaleFor(bmp.width, bmp.height, edge)
                if (scale < 1f || rotation != 0f) {
                    val m = Matrix().apply { postScale(scale, scale); postRotate(rotation) }
                    val next = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    if (next !== bmp) bmp.recycle()
                    bmp = next
                    rotation = 0f // turned once
                }
                val out = ByteArrayOutputStream(target.maxBytes.coerceIn(16 * 1024, 4 * 1024 * 1024))
                while (true) {
                    out.reset()
                    bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    if (out.size() <= target.maxBytes || quality <= target.minQuality) break
                    quality = maxOf(target.minQuality, quality - 5)
                }
                // Still too big at the lowest quality (a noisy photo): a smaller edge, down to the hard floor.
                val smaller = (maxOf(bmp.width, bmp.height) * 0.85f).toInt()
                if (out.size() <= target.maxBytes || smaller < target.minEdge) return out.toByteArray()
                edge = smaller
            }
        } finally {
            bmp.recycle()
        }
    }

    /** Deletes every staged outgoing file (sign-out). */
    fun clearAll() {
        runCatching { File(context.cacheDir, "outgoing").deleteRecursively() }
    }

    fun cleanup(d: DraftAttachment) {
        runCatching { d.file.parentFile?.takeIf { it.parentFile == outDir }?.deleteRecursively() }
    }
}
