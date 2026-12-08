package app.kiro.attach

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

class AttachmentTooLarge(val limitBytes: Long) : Exception("Datei ist größer als ${limitBytes / (1024 * 1024)} MB")

/** Size and type rules, separate from Android so they are unit-tested. */
object AttachmentPolicy {
    const val MAX_FILE_BYTES = 15L * 1024 * 1024
    const val MAX_IMAGE_EDGE = 2048
    const val JPEG_QUALITY = 85

    /** 0.9.5: photos in one go from the picker (was 5). */
    const val MAX_PHOTOS = 40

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
    fun sampleSize(width: Int, height: Int, maxEdge: Int = MAX_IMAGE_EDGE): Int {
        var sample = 1
        var edge = maxOf(width, height)
        while (edge / 2 >= maxEdge) {
            edge /= 2
            sample *= 2
        }
        return sample
    }

    /** Final scale factor after sampling (1.0 = no further scaling). */
    fun scaleFor(width: Int, height: Int, maxEdge: Int = MAX_IMAGE_EDGE): Float {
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

    /** Reads, downscales (images) and base64-encodes for the wire. Runs off the main thread. */
    suspend fun toOutgoing(d: DraftAttachment): OutgoingAttachment = withContext(Dispatchers.IO) {
        if (d.isImage) {
            val jpeg = downscaleToJpeg(d.file)
            val name = d.displayName.substringBeforeLast('.') + ".jpg"
            OutgoingAttachment.Image(name, Base64.encodeToString(jpeg, Base64.NO_WRAP))
        } else {
            val b64 = Base64.encodeToString(d.file.readBytes(), Base64.NO_WRAP)
            OutgoingAttachment.File(d.displayName, "data:${d.mime};base64,$b64")
        }
    }

    private fun downscaleToJpeg(file: File): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val opts = BitmapFactory.Options().apply { inSampleSize = AttachmentPolicy.sampleSize(bounds.outWidth, bounds.outHeight) }
        var bmp = BitmapFactory.decodeFile(file.path, opts) ?: throw IllegalStateException("Bild nicht lesbar")
        val scale = AttachmentPolicy.scaleFor(bmp.width, bmp.height)
        val rotation = runCatching {
            when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)
        if (scale < 1f || rotation != 0f) {
            val m = Matrix().apply { postScale(scale, scale); postRotate(rotation) }
            val next = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (next !== bmp) bmp.recycle()
            bmp = next
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, AttachmentPolicy.JPEG_QUALITY, out)
        bmp.recycle()
        return out.toByteArray()
    }

    /** Deletes every staged outgoing file (sign-out). */
    fun clearAll() {
        runCatching { File(context.cacheDir, "outgoing").deleteRecursively() }
    }

    fun cleanup(d: DraftAttachment) {
        runCatching { d.file.parentFile?.takeIf { it.parentFile == outDir }?.deleteRecursively() }
    }
}
