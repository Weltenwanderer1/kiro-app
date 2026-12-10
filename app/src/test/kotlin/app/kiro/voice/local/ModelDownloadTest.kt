package app.kiro.voice.local

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The download of a model: checks, resume, abort, and what ends up on disk. Everything with a fake network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ModelDownloadTest {
    private lateinit var root: File

    @Before fun setUp() { root = Files.createTempDirectory("stt-test").toFile() }
    @After fun tearDown() { root.deleteRecursively() }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private val encBytes = ByteArray(300_000) { (it * 31).toByte() }
    private val tokBytes = "a 0\nb 1\n".toByteArray()

    private fun model(encUrl: String = "https://example.test/enc", tokUrl: String = "https://example.test/tok", encSha: String = sha(encBytes)) = SpeechModel(
        id = "test-model", label = "Test", engine = Engine.WHISPER, note = "", license = "MIT",
        files = listOf(
            ModelFile(SpeechModels.ENCODER, encUrl, encBytes.size.toLong(), encSha),
            ModelFile(SpeechModels.TOKENS, tokUrl, tokBytes.size.toLong(), sha(tokBytes)),
        ),
    )

    /** Serves [bodies] by URL; records every request. */
    private class FakeFetcher(val bodies: Map<String, ByteArray>) : ModelFetcher {
        val requests = mutableListOf<Pair<String, Long>>()
        var finalUrl: String? = null
        var code: Int? = null
        /** After this many bytes the stream fails once (a dropped connection). */
        var dropAfter: Int? = null
        var ignoreRange = false
        var extra = 0

        override fun open(url: String, from: Long): FetchResponse {
            requests += url to from
            val all = bodies[url] ?: return FetchResponse(404, 0, url, null)
            val start = if (ignoreRange) 0 else from.toInt()
            val body = all.copyOfRange(start, all.size) + ByteArray(extra)
            val drop = dropAfter
            val stream: InputStream = if (drop != null && body.size > drop) {
                dropAfter = null
                object : InputStream() {
                    var pos = 0
                    override fun read(): Int = if (pos < drop) body[pos++].toInt() and 0xFF else throw IOException("connection reset")
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (pos >= drop) throw IOException("connection reset")
                        val n = minOf(len, drop - pos)
                        System.arraycopy(body, pos, b, off, n); pos += n
                        return n
                    }
                }
            } else ByteArrayInputStream(body)
            val c = code ?: if (from > 0 && !ignoreRange) 206 else 200
            return FetchResponse(c, body.size.toLong(), finalUrl ?: url, stream)
        }
    }

    private fun serve() = FakeFetcher(mapOf("https://example.test/enc" to encBytes, "https://example.test/tok" to tokBytes))
    private fun downloader(f: ModelFetcher, free: Long? = null) = ModelDownloader(ModelStore(root), f, freeBytes = { free })

    @Test
    fun aGoodDownloadIsVerifiedStoredAndMarkedReady() {
        val store = ModelStore(root)
        val m = model()
        assertFalse(store.isReady(m))
        val progress = mutableListOf<Long>()
        val r = downloader(serve()).download(m, { false }) { d, _ -> progress += d }
        assertEquals(DownloadResult.Done, r)
        assertTrue(store.isReady(m))
        assertEquals(encBytes.toList(), store.file(m, SpeechModels.ENCODER).readBytes().toList())
        assertEquals(m.totalBytes, progress.last())
        assertTrue("progress only grows", progress.zipWithNext().all { (a, b) -> b >= a })
        assertTrue("no .part is left", store.dir(m).listFiles()!!.none { it.name.endsWith(ModelDownloader.PART) })
    }

    @Test
    fun aWrongChecksumIsRejectedAndNothingIsKept() {
        val store = ModelStore(root)
        val m = model(encSha = "0".repeat(64))
        val r = downloader(serve()).download(m, { false }) { _, _ -> }
        assertTrue(r is DownloadResult.Failed)
        assertTrue((r as DownloadResult.Failed).message.contains("Prüfsumme"))
        assertFalse(store.isReady(m))
        assertFalse(store.file(m, SpeechModels.ENCODER).exists())
        assertFalse(File(store.dir(m), SpeechModels.ENCODER + ModelDownloader.PART).exists())
        assertFalse("no marker without verification", File(store.dir(m), ModelStore.MARKER).exists())
    }

    @Test
    fun aSourceWithoutHttpsIsRefusedBeforeAnyRequest() {
        val f = serve()
        val m = model(encUrl = "http://example.test/enc")
        val r = downloader(f).download(m, { false }) { _, _ -> }
        assertTrue(r is DownloadResult.Failed)
        assertTrue((r as DownloadResult.Failed).message.contains("HTTPS"))
        assertTrue("not a single request went out", f.requests.isEmpty())
    }

    @Test
    fun aRedirectToPlainHttpIsRefused() {
        val f = serve().also { it.finalUrl = "http://evil.test/enc" }
        val store = ModelStore(root)
        val m = model()
        val r = downloader(f).download(m, { false }) { _, _ -> }
        assertTrue(r is DownloadResult.Failed)
        assertTrue((r as DownloadResult.Failed).message.contains("unverschlüsselt"))
        assertFalse(store.isReady(m))
        assertFalse(File(store.dir(m), SpeechModels.ENCODER + ModelDownloader.PART).exists())
    }

    @Test
    fun theFileNamesComeFromTheCatalogNotFromTheNetwork() {
        // Whatever the server says about itself, the file lands under the catalog's name inside the model folder.
        val f = serve().also { it.finalUrl = "https://example.test/../../etc/passwd" }
        val store = ModelStore(root)
        val m = model()
        assertEquals(DownloadResult.Done, downloader(f).download(m, { false }) { _, _ -> })
        assertEquals(setOf(SpeechModels.ENCODER, SpeechModels.TOKENS, ModelStore.MARKER), store.dir(m).list()!!.toSet())
        runCatching { store.file(m, "../evil") }.let { assertTrue(it.isFailure) }
    }

    @Test
    fun aDroppedConnectionKeepsThePartAndTheNextTryResumes() {
        val f = serve().also { it.dropAfter = 100_000 }
        val store = ModelStore(root)
        val m = model()
        val d = downloader(f)
        val first = d.download(m, { false }) { _, _ -> }
        assertTrue(first is DownloadResult.Failed)
        assertFalse(store.isReady(m))
        val part = File(store.dir(m), SpeechModels.ENCODER + ModelDownloader.PART)
        assertEquals(100_000L, part.length())

        val second = d.download(m, { false }) { _, _ -> }
        assertEquals(DownloadResult.Done, second)
        assertTrue(store.isReady(m))
        assertEquals("the second request asked for the rest only", 100_000L, f.requests.last { it.first.endsWith("/enc") }.second)
        assertEquals(encBytes.toList(), store.file(m, SpeechModels.ENCODER).readBytes().toList())
    }

    @Test
    fun aServerThatIgnoresTheRangeStartsOver() {
        val f = serve().also { it.dropAfter = 50_000 }
        val m = model()
        val d = downloader(f)
        d.download(m, { false }) { _, _ -> }
        f.ignoreRange = true
        assertEquals(DownloadResult.Done, d.download(m, { false }) { _, _ -> })
        assertTrue(ModelStore(root).isReady(m))
    }

    @Test
    fun cancellingStopsAtOnceAndNothingIsMarkedReady() {
        val store = ModelStore(root)
        val m = model()
        var polls = 0
        val r = downloader(serve()).download(m, { ++polls > 3 }) { _, _ -> }
        assertEquals(DownloadResult.Cancelled, r)
        assertFalse(store.isReady(m))
        assertFalse(File(store.dir(m), ModelStore.MARKER).exists())
    }

    @Test
    fun moreBytesThanTheCatalogSaysAreRefused() {
        val f = serve().also { it.extra = 10 }
        val store = ModelStore(root)
        val m = model()
        val r = downloader(f).download(m, { false }) { _, _ -> }
        assertTrue(r is DownloadResult.Failed)
        assertFalse(store.isReady(m))
        assertFalse(File(store.dir(m), SpeechModels.ENCODER + ModelDownloader.PART).exists())
    }

    @Test
    fun aServerErrorIsReportedAndKeepsNothing() {
        val f = serve().also { it.code = 503 }
        val r = downloader(f).download(model(), { false }) { _, _ -> }
        assertTrue(r is DownloadResult.Failed)
        assertTrue((r as DownloadResult.Failed).message.contains("503"))
        assertFalse(ModelStore(root).isReady(model()))
    }

    @Test
    fun tooLittleFreeSpaceFailsBeforeTheFirstByte() {
        val f = serve()
        val r = downloader(f, free = 1_000).download(model(), { false }) { _, _ -> }
        assertTrue(r is DownloadResult.Failed)
        assertTrue((r as DownloadResult.Failed).message.contains("Speicher"))
        assertTrue(f.requests.isEmpty())
    }

    @Test
    fun anInstalledModelIsNotDownloadedAgain() {
        val f = serve()
        val m = model()
        val d = downloader(f)
        assertEquals(DownloadResult.Done, d.download(m, { false }) { _, _ -> })
        val before = f.requests.size
        assertEquals(DownloadResult.Done, d.download(m, { false }) { _, _ -> })
        assertEquals(before, f.requests.size)
    }

    @Test
    fun aDamagedOrChangedInstallIsNoLongerReadyAndDeleteRemovesEverything() {
        val store = ModelStore(root)
        val m = model()
        downloader(serve()).download(m, { false }) { _, _ -> }
        assertTrue(store.isReady(m))
        store.file(m, SpeechModels.ENCODER).writeBytes(ByteArray(10)) // truncated
        assertFalse(store.isReady(m))

        downloader(serve()).download(m, { false }) { _, _ -> } // repairs
        assertTrue(store.isReady(m))
        store.delete(m)
        assertFalse(store.dir(m).exists())
        assertFalse(store.isReady(m))
        assertEquals(0L, store.bytesOnDisk(m))
    }

    @Test
    fun theCatalogIsSane() {
        val ids = SpeechModels.all.map { it.id }
        assertEquals("ids are unique", ids.size, ids.toSet().size)
        for (m in SpeechModels.all) {
            for (f in m.files) {
                assertTrue("${m.id}/${f.name} is https", f.url.startsWith("https://huggingface.co/csukuangfj/"))
                assertTrue("${f.name}: 64 hex", Regex("[0-9a-f]{64}").matches(f.sha256))
                assertTrue("${f.name}: size", f.bytes > 0)
                assertTrue("${f.name}: a plain file name", !f.name.contains('/') && !f.name.contains(".."))
                assertTrue("${f.name}: pinned to a commit, not a branch", Regex("/resolve/[0-9a-f]{40}/").containsMatchIn(f.url))
            }
            assertEquals("every model names the same local files per engine", true, m.files.any { it.name == SpeechModels.TOKENS })
            assertTrue(m.license == "MIT" || m.license == "CC-BY-4.0")
        }
        assertEquals(SpeechModels.PARAKEET_V3, SpeechModels.default)
        assertEquals(Engine.PARAKEET, SpeechModels.default.engine)
        assertTrue(SpeechModels.PARAKEET_V3.files.any { it.name == SpeechModels.JOINER })
        assertEquals("671 MB", SpeechModels.sizeText(SpeechModels.PARAKEET_V3.totalBytes))
        assertEquals("375 MB", SpeechModels.sizeText(SpeechModels.WHISPER_SMALL.totalBytes))
        assertNull(SpeechModels.byId("nope"))
    }
}

/** The state machine behind the settings: Missing → Downloading → Ready / Failed, cancel, delete. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechModelManagerTest {
    private lateinit var root: File

    @Before fun setUp() { root = Files.createTempDirectory("stt-mgr").toFile() }
    @After fun tearDown() { root.deleteRecursively() }

    private val data = ByteArray(4_000) { it.toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun model(sha: String = sha(data)) = SpeechModel(
        "m1", "M", Engine.WHISPER, "", "MIT", listOf(ModelFile(SpeechModels.TOKENS, "https://example.test/t", data.size.toLong(), sha)),
    )

    private fun TestScope.manager(m: SpeechModel, fetcher: ModelFetcher): SpeechModelManager {
        val store = ModelStore(root)
        val d = StandardTestDispatcher(testScheduler)
        return SpeechModelManager(backgroundScope, store, ModelDownloader(store, fetcher, freeBytes = { null }), io = d, models = listOf(m))
    }

    private val ok = ModelFetcher { url, _ -> FetchResponse(200, data.size.toLong(), url, ByteArrayInputStream(data)) }

    @Test
    fun missingThenDownloadingThenReady() = runTest {
        val m = model()
        val mgr = manager(m, ok)
        mgr.refresh(); runCurrent()
        assertEquals(ModelState.Missing, mgr.states.value["m1"])
        mgr.download(m)
        assertTrue(mgr.states.value["m1"] is ModelState.Downloading)
        runCurrent()
        assertEquals(ModelState.Ready, mgr.states.value["m1"])
        assertTrue(mgr.isReady(m))
    }

    @Test
    fun aBadChecksumEndsInFailedWithAMessage() = runTest {
        val m = model(sha = "f".repeat(64))
        val mgr = manager(m, ok)
        mgr.download(m); runCurrent()
        val s = mgr.states.value["m1"]
        assertTrue(s is ModelState.Failed)
        assertTrue((s as ModelState.Failed).message.contains("Prüfsumme"))
        assertFalse(mgr.isReady(m))
    }

    @Test
    fun cancelGoesBackToMissingAndALaterDownloadWorks() = runTest {
        val m = model()
        var calls = 0
        val counting = ModelFetcher { url, _ -> calls++; FetchResponse(200, data.size.toLong(), url, ByteArrayInputStream(data)) }
        val mgr = manager(m, counting)
        mgr.download(m)
        mgr.cancelDownload() // before the job got to run: it stops at the first check
        runCurrent()
        assertEquals(ModelState.Missing, mgr.states.value["m1"])
        assertEquals("no request after the cancel", 0, calls)
        assertFalse(mgr.isReady(m))

        mgr.download(m)
        runCurrent()
        assertEquals(ModelState.Ready, mgr.states.value["m1"])
    }

    @Test
    fun ensureStartsAMissingModelWithoutAskingAndOnlyOnce() = runTest {
        val m = model()
        var calls = 0
        val counting = ModelFetcher { url, _ -> calls++; FetchResponse(200, data.size.toLong(), url, ByteArrayInputStream(data)) }
        val mgr = manager(m, counting)
        assertTrue("started", mgr.ensure(m))
        assertTrue(mgr.states.value["m1"] is ModelState.Downloading)
        assertFalse("one already runs", mgr.ensure(m))
        runCurrent()
        assertEquals(ModelState.Ready, mgr.states.value["m1"])
        assertEquals(1, calls)
        assertFalse("nothing to do once it is there", mgr.ensure(m))
        assertEquals(1, calls)
    }

    @Test
    fun ensureSeesAModelThatIsAlreadyOnDiskEvenBeforeTheFirstRefresh() = runTest {
        val m = model()
        val mgr = manager(m, ok)
        mgr.download(m); runCurrent()
        val fresh = manager(m, ModelFetcher { _, _ -> error("no request expected") })
        assertEquals(ModelState.Missing, fresh.states.value["m1"])
        assertFalse(fresh.ensure(m))
        assertEquals(ModelState.Ready, fresh.states.value["m1"])
    }

    @Test
    fun ensureNeverRetriesAFailedDownloadByItself() = runTest {
        val m = model(sha = "f".repeat(64))
        var calls = 0
        val counting = ModelFetcher { url, _ -> calls++; FetchResponse(200, data.size.toLong(), url, ByteArrayInputStream(data)) }
        val mgr = manager(m, counting)
        assertTrue(mgr.ensure(m)); runCurrent()
        assertTrue(mgr.states.value["m1"] is ModelState.Failed)
        assertFalse("a wrong checksum must not cost the whole download again on every call", mgr.ensure(m))
        runCurrent()
        assertEquals(1, calls)
        mgr.download(m) // the explicit "Erneut versuchen" does retry
        runCurrent()
        assertEquals(2, calls)
    }

    @Test
    fun ensureKeepsTheProtectionNoPlainHttp() = runTest {
        val m = SpeechModel("m1", "M", Engine.WHISPER, "", "MIT", listOf(ModelFile(SpeechModels.TOKENS, "http://example.test/t", data.size.toLong(), sha(data))))
        var calls = 0
        val mgr = manager(m, ModelFetcher { url, _ -> calls++; FetchResponse(200, data.size.toLong(), url, ByteArrayInputStream(data)) })
        mgr.ensure(m); runCurrent()
        assertTrue(mgr.states.value["m1"] is ModelState.Failed)
        assertEquals("not a single request over http", 0, calls)
    }

    @Test
    fun deleteRemovesAReadyModel() = runTest {
        val m = model()
        val mgr = manager(m, ok)
        mgr.download(m); runCurrent()
        assertEquals(ModelState.Ready, mgr.states.value["m1"])
        mgr.delete(m); runCurrent()
        assertEquals(ModelState.Missing, mgr.states.value["m1"])
        assertFalse(mgr.isReady(m))
        assertFalse(File(root, "m1").exists())
    }

    @Test
    fun aSecondDownloadWhileOneRunsIsIgnored() = runTest {
        val m = model()
        var calls = 0
        val counting = ModelFetcher { url, _ -> calls++; FetchResponse(200, data.size.toLong(), url, ByteArrayInputStream(data)) }
        val mgr = manager(m, counting)
        mgr.download(m); mgr.download(m)
        runCurrent()
        assertEquals(1, calls)
    }

    @Test
    fun refreshFindsAnInstalledModel() = runTest {
        val m = model()
        val store = ModelStore(root)
        ModelDownloader(store, ok, freeBytes = { null }).download(m, { false }) { _, _ -> }
        val mgr = manager(m, ok)
        mgr.refresh(); runCurrent()
        assertEquals(ModelState.Ready, mgr.states.value["m1"])
    }
}
