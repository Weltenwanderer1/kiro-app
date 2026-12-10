package app.kiro.voice.local

import app.kiro.i18n.Lang
import app.kiro.R
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Where the downloaded models live (app-private storage, never in the APK). A model counts as installed only when its marker
 * file says every file was downloaded AND verified against the catalog's SHA-256; the marker is written last and removed first.
 */
class ModelStore(private val root: File) {
    fun dir(model: SpeechModel): File = File(root, model.id)

    fun file(model: SpeechModel, name: String): File {
        require(model.files.any { it.name == name }) { "not a file of ${model.id}: $name" }
        return File(dir(model), name)
    }

    private fun marker(model: SpeechModel) = File(dir(model), MARKER)

    private fun expectedMarker(model: SpeechModel): String =
        model.files.joinToString("\n") { "${it.name}:${it.bytes}:${it.sha256}" }

    /** True when the marker matches the catalog and every file is on disk with the right length. Cheap: no hashing. */
    fun isReady(model: SpeechModel): Boolean {
        val m = marker(model)
        if (!m.isFile) return false
        val text = try { m.readText() } catch (e: IOException) { return false }
        if (text != expectedMarker(model)) return false
        return model.files.all { f -> File(dir(model), f.name).let { it.isFile && it.length() == f.bytes } }
    }

    fun markReady(model: SpeechModel) {
        dir(model).mkdirs()
        marker(model).writeText(expectedMarker(model))
    }

    /** Removes the whole model, partial downloads included. */
    fun delete(model: SpeechModel) {
        marker(model).delete()
        dir(model).deleteRecursively()
    }

    /** Bytes of this model currently on disk (also the unfinished parts): shown next to "Löschen". */
    fun bytesOnDisk(model: SpeechModel): Long = dir(model).listFiles()?.sumOf { it.length() } ?: 0L

    /** Free space of the volume the models live on, or null if it cannot be told. */
    fun freeBytes(): Long? = try { root.also { it.mkdirs() }.usableSpace.takeIf { it > 0 } } catch (e: Throwable) { null }

    companion object {
        const val MARKER = "verified.txt"
    }
}

/** One HTTP answer for a model file. */
class FetchResponse(val code: Int, val contentLength: Long, val finalUrl: String, val body: InputStream?, private val closer: () -> Unit = {}) {
    fun close() = try { closer() } catch (e: Throwable) { }
}

/** The network side of the download; tests replace it. */
fun interface ModelFetcher {
    /** GET [url], from byte [from] on (a `Range` request when [from] > 0). Throws [IOException] when the network fails. */
    fun open(url: String, from: Long): FetchResponse
}

/** The real thing: a plain OkHttp client. Deliberately NOT the app's session client: no cookies, no server credentials go to a third party. */
class OkHttpModelFetcher(private val client: OkHttpClient = defaultClient()) : ModelFetcher {
    override fun open(url: String, from: Long): FetchResponse {
        val req = Request.Builder().url(url).apply { if (from > 0) header("Range", "bytes=$from-") }.build()
        val call = client.newCall(req)
        val resp = call.execute()
        return FetchResponse(resp.code, resp.body.contentLength(), resp.request.url.toString(), resp.body.byteStream()) { resp.close() }
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(app.kiro.net.HttpsOnlyInterceptor())
            .addNetworkInterceptor(app.kiro.net.HttpsOnlyInterceptor())
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }
}

sealed interface DownloadResult {
    data object Done : DownloadResult
    data object Cancelled : DownloadResult
    data class Failed(val message: String) : DownloadResult
}

/**
 * Downloads one catalog model: HTTPS only (also after redirects), file names and sizes from the catalog, resume of an unfinished
 * file, SHA-256 of every file before it is kept, nothing is marked ready until all files passed.
 */
class ModelDownloader(
    private val store: ModelStore,
    private val fetcher: ModelFetcher,
    private val freeBytes: () -> Long? = { store.freeBytes() },
) {
    /** [onProgress] gets (bytes of the whole model so far, bytes in total) - from the downloading thread. */
    fun download(model: SpeechModel, isCancelled: () -> Boolean, onProgress: (Long, Long) -> Unit): DownloadResult {
        try {
            if (store.isReady(model)) return DownloadResult.Done
            val dir = store.dir(model)
            dir.mkdirs()
            val free = freeBytes()
            val need = model.totalBytes - store.bytesOnDisk(model)
            if (free != null && free < need + SPARE) {
                return DownloadResult.Failed(Lang.s(R.string.speech_download_low_space, SpeechModels.sizeText(need + SPARE), SpeechModels.sizeText(free)))
            }
            var done = 0L
            for (f in model.files) {
                if (isCancelled()) return DownloadResult.Cancelled
                val r = fetchFile(model, f, done, isCancelled, onProgress)
                if (r != null) return r
                done += f.bytes
                onProgress(done, model.totalBytes)
            }
            store.markReady(model)
            return DownloadResult.Done
        } catch (c: CancelledException) {
            return DownloadResult.Cancelled
        } catch (e: IOException) {
            return DownloadResult.Failed(Lang.s(R.string.speech_download_aborted, e.message ?: Lang.s(R.string.speech_download_network)))
        } catch (e: Exception) {
            return DownloadResult.Failed(Lang.s(R.string.speech_download_failed))
        }
    }

    private class CancelledException : RuntimeException()

    /** null = the file is complete and verified in its final place; otherwise the result to return. */
    private fun fetchFile(model: SpeechModel, f: ModelFile, before: Long, isCancelled: () -> Boolean, onProgress: (Long, Long) -> Unit): DownloadResult? {
        if (!f.url.startsWith("https://")) return DownloadResult.Failed(Lang.s(R.string.speech_download_not_https))
        val target = store.file(model, f.name)
        if (target.isFile && target.length() == f.bytes && sha256(target) == f.sha256) return null // an earlier run finished this one
        target.delete()
        val part = File(target.parentFile, f.name + PART)
        if (part.isFile && part.length() > f.bytes) part.delete()
        var have = if (part.isFile) part.length() else 0L

        if (have < f.bytes) {
            val failed = fetchInto(model, f, part, have, before, isCancelled, onProgress)
            if (failed != null) return failed
        }
        if (part.length() != f.bytes) {
            // Cut short: keep the part so the next try resumes, but do not call this a success.
            return DownloadResult.Failed(Lang.s(R.string.speech_download_incomplete, part.length(), f.bytes))
        }
        if (sha256(part) != f.sha256) {
            part.delete()
            return DownloadResult.Failed(Lang.s(R.string.speech_download_checksum, f.name))
        }
        if (!part.renameTo(target)) { part.delete(); return DownloadResult.Failed(Lang.s(R.string.speech_download_cannot_save, f.name)) }
        return null
    }

    private fun fetchInto(model: SpeechModel, f: ModelFile, part: File, haveAlready: Long, before: Long, isCancelled: () -> Boolean, onProgress: (Long, Long) -> Unit): DownloadResult? {
        var have = haveAlready
        val resp = fetcher.open(f.url, have)
        try {
            if (!resp.finalUrl.startsWith("https://")) { part.delete(); return DownloadResult.Failed(Lang.s(R.string.speech_download_redirect_insecure)) }
            val append = when (resp.code) {
                206 -> have > 0
                200 -> false // the server ignored the range: start again
                else -> return DownloadResult.Failed(Lang.s(R.string.speech_download_server_error, resp.code))
            }
            if (!append) have = 0
            val body = resp.body ?: return DownloadResult.Failed(Lang.s(R.string.speech_download_no_data))
            part.parentFile?.mkdirs()
            java.io.FileOutputStream(part, append).use { out ->
                val buf = ByteArray(1 shl 16)
                var written = have
                var lastReport = 0L
                while (true) {
                    if (isCancelled()) throw CancelledException()
                    val n = body.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    written += n
                    if (written > f.bytes) { out.close(); part.delete(); return DownloadResult.Failed(Lang.s(R.string.speech_download_too_big, f.name)) }
                    if (written - lastReport >= REPORT_EVERY) { lastReport = written; onProgress(before + written, model.totalBytes) }
                }
            }
        } finally {
            resp.close()
        }
        return null
    }

    companion object {
        const val PART = ".part"
        private const val REPORT_EVERY = 256L * 1024
        /** Room left for the app after the download. */
        const val SPARE = 200L * 1024 * 1024

        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
