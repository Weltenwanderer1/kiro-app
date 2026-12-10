package app.kiro.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.protocol.GatewayHttp
import app.kiro.protocol.ServerUnreachableException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** Files the agent sent (`MEDIA:` lines), fetched through `/api/fs/download` and kept in the app cache. */
class MediaCache(private val context: Context, private val http: () -> GatewayHttp?) {
    private val dir get() = File(context.cacheDir, "media").apply { mkdirs() }
    private val locks = mutableMapOf<String, Mutex>()
    private val bitmaps = object : android.util.LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private fun key(path: String): String =
        MessageDigest.getInstance("SHA-1").digest(path.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)

    /** Only finished downloads count; a leftover `.part` from an aborted transfer is never served. */
    fun cached(path: String): File? = File(dir, key(path)).listFiles()?.firstOrNull { it.isFile && !it.name.endsWith(PART) }

    suspend fun fetch(path: String): File {
        cached(path)?.let { return it }
        val lock = synchronized(locks) { locks.getOrPut(path) { Mutex() } }
        return lock.withLock {
            cached(path)?.let { return@withLock it }
            val h = http() ?: throw IllegalStateException(Lang.s(R.string.media_not_signed_in))
            val name = path.substringAfterLast('/').ifBlank { "datei" }
            val target = File(File(dir, key(path)).apply { mkdirs() }, name)
            val part = File(target.parentFile, name + PART)
            try {
                // Download, copy and close all on IO: closing a half-read body touches the socket too.
                withContext(Dispatchers.IO) {
                    h.download(path).use { t ->
                        val written = part.outputStream().use { out -> t.stream.copyTo(out) }
                        if (t.length >= 0 && written != t.length) throw ServerUnreachableException(app.kiro.protocol.verbatim(Lang.s(R.string.media_download_incomplete, written, t.length)))
                    }
                }
                if (!part.renameTo(target)) throw ServerUnreachableException(app.kiro.protocol.verbatim(Lang.s(R.string.media_save_failed)))
            } finally {
                part.delete() // no-op after a successful rename; removes the fragment after any failure or cancel
            }
            target
        }
    }

    /** Decoded, downsampled preview; cached in memory. */
    suspend fun preview(file: File, maxEdge: Int = 1280): Bitmap? = withContext(Dispatchers.IO) {
        bitmaps.get(file.path)?.let { return@withContext it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return@withContext null
        var sample = 1
        var edge = maxOf(bounds.outWidth, bounds.outHeight)
        while (edge / 2 >= maxEdge) { edge /= 2; sample *= 2 }
        val bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
        if (bmp != null) bitmaps.put(file.path, bmp)
        bmp
    }

    companion object {
        const val PART = ".part"
    }

    fun clear() {
        dir.deleteRecursively()
        bitmaps.evictAll()
    }
}
