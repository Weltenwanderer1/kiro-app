package app.kiro.update

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.Settings
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith
import app.kiro.dist.DistException
import app.kiro.dist.DistHttp
import app.kiro.dist.forDist
import kotlinx.coroutines.runBlocking
import org.junit.Assert.fail
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

private fun fixture(name: String): String =
    UpdateParseAndDecisionTest::class.java.getResourceAsStream("/fixtures/real/$name")!!.bufferedReader().readText()

private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private const val CERT = "412cd4ce6fd52c0e7f1e37c11ca62e981a5e74094829abefeaf7515d16f6d94e"

private fun info(code: Long = 700, size: Long = 100, sha: String = "a".repeat(64), cert: String = CERT, apk: String = "kiro-v0.7.0.apk") =
    UpdateInfo("0.7.0", code, apk, size, sha, cert, "notes")

/** `latest.json` as the server writes it (REAL fixture, curl 2026-12-06) and the damaged variants (synthetic). */
class UpdateParseAndDecisionTest {
    @Test fun `the real latest json is understood`() {
        val i = UpdateParser.parse(fixture("latest.json"))!!
        assertEquals("0.6.0", i.versionName)
        assertEquals(600L, i.versionCode)
        assertEquals("kiro-v0.6.0.apk", i.apk)
        assertEquals(56_815_534L, i.size)
        assertEquals("7c5ffb8068c4033f6310a83689668169900d9f302bd3f7cb36c5e21dffaeb2da", i.sha256)
        assertEquals(CERT, i.certSha256)
        assertEquals("Gespräch bei Bildschirm aus, Hey Kiro", i.notes)
    }

    @Test fun `newer same older version code`() {
        val real = UpdateParser.parse(fixture("latest.json"))
        assertTrue("600 announced, 500 installed", UpdateDecision.of(500, real) is UpdateCheck.Available)
        assertEquals("same code: nothing", UpdateCheck.UpToDate, UpdateDecision.of(600, real))
        assertEquals("older code on the server (rollback): nothing", UpdateCheck.UpToDate, UpdateDecision.of(700, real))
    }

    @Test fun `broken json is unusable, never an update`() {
        for (bad in listOf("", "   ", "not json", "[]", "null", "{}", "{\"versionName\":", "\"x\"", "{\"versionCode\":\"abc\"}")) {
            assertNull("[$bad]", UpdateParser.parse(bad))
            assertEquals(UpdateCheck.Unusable, UpdateDecision.of(1, UpdateParser.parse(bad)))
        }
    }

    private fun json(
        name: String = "0.7.0", code: String = "700", apk: String = "kiro-v0.7.0.apk", size: String = "100",
        sha: String = "\"${"a".repeat(64)}\"", cert: String = "\"$CERT\"", notes: String = "\"n\"",
    ) = """{"versionName":"$name","versionCode":$code,"apk":"$apk","size":$size,"sha256":$sha,"certSha256":$cert,"notes":$notes}"""

    @Test fun `every field is checked`() {
        assertNotNull(UpdateParser.parse(json()))
        assertNull("no version name", UpdateParser.parse(json(name = "")))
        assertNull("odd version name", UpdateParser.parse(json(name = "latest; rm")))
        assertNull("code zero", UpdateParser.parse(json(code = "0")))
        assertNull("code negative", UpdateParser.parse(json(code = "-1")))
        assertNull("code text", UpdateParser.parse(json(code = "\"700\"x")))
        assertNull("size zero", UpdateParser.parse(json(size = "0")))
        assertNull("size absurd", UpdateParser.parse(json(size = "99999999999")))
        assertNull("hash too short", UpdateParser.parse(json(sha = "\"abc\"")))
        assertNull("hash not hex", UpdateParser.parse(json(sha = "\"${"z".repeat(64)}\"")))
        assertNull("hash is a number", UpdateParser.parse(json(sha = "123")))
        assertNull("cert missing", UpdateParser.parse(json(cert = "null")))
        assertNull("cert too short", UpdateParser.parse(json(cert = "\"abc\"")))
        assertEquals("hex is lower-cased", "a".repeat(64), UpdateParser.parse(json(sha = "\"${"A".repeat(64)}\""))!!.sha256)
        assertEquals("notes may be missing", "", UpdateParser.parse(json(notes = "null"))!!.notes)
    }

    @Test fun `the apk name is a plain file name on the same server`() {
        for (bad in listOf("../kiro.apk", "/etc/kiro.apk", "a/b.apk", "http://evil/kiro.apk", "kiro.apk?x=1", "kiro.zip", ".apk", "kiro v.apk", "..", "kiro..apk/", "")) {
            assertNull("[$bad]", UpdateParser.parse(json(apk = bad.replace("\\", "\\\\"))))
        }
        assertNotNull(UpdateParser.parse(json(apk = "kiro-v0.7.0.apk")))
    }

    @Test fun `unknown fields are ignored`() {
        val extra = json().dropLast(1) + ""","future":{"x":1},"channel":"beta"}"""
        assertNotNull(UpdateParser.parse(extra))
    }
}

/** The chain of checks before Android is asked to install anything. Every deviation: no installation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateVerifierTest {
    private val good = info(code = 700, size = 100, sha = "a".repeat(64))
    private val apk = ApkFacts("app.kiro", 700, setOf(CERT))
    private fun verify(
        i: UpdateInfo = good, size: Long = 100, sha: String = "a".repeat(64), facts: ApkFacts? = apk,
        installedPackage: String = "app.kiro", installedCode: Long = 600, installedSigners: Set<String> = setOf(CERT),
    ) = UpdateVerifier.verify(i, size, sha, facts, installedPackage, installedCode, installedSigners)

    private fun rejected(v: Verdict) = (v as Verdict.Rejected).reason

    @Test fun `everything right passes`() = assertEquals(Verdict.Ok, verify())

    @Test fun `wrong size`() = assertEquals(Reject.SIZE, rejected(verify(size = 99)))
    @Test fun `wrong hash`() = assertEquals(Reject.HASH, rejected(verify(sha = "b".repeat(64))))
    @Test fun `hash compare ignores case only`() {
        assertEquals(Verdict.Ok, verify(sha = "A".repeat(64)))
    }
    @Test fun `unreadable file`() = assertEquals(Reject.UNREADABLE, rejected(verify(facts = null)))
    @Test fun `wrong package name`() = assertEquals(Reject.PACKAGE, rejected(verify(facts = apk.copy(packageName = "app.evil"))))
    @Test fun `no package name`() = assertEquals(Reject.PACKAGE, rejected(verify(facts = apk.copy(packageName = null))))
    @Test fun `the installed app must be ours too`() = assertEquals(Reject.PACKAGE, rejected(verify(installedPackage = "app.kiro.debug")))
    @Test fun `version code in the file is not the announced one`() = assertEquals(Reject.VERSION, rejected(verify(facts = apk.copy(versionCode = 701))))
    @Test fun `not newer than installed is a downgrade`() {
        assertEquals(Reject.DOWNGRADE, rejected(verify(installedCode = 700)))
        assertEquals(Reject.DOWNGRADE, rejected(verify(installedCode = 800)))
    }
    @Test fun `foreign certificate`() = assertEquals(Reject.SIGNER, rejected(verify(facts = apk.copy(signerSha256 = setOf("c".repeat(64))))))
    @Test fun `certificate equals the installed one but not the announced one`() {
        val other = "d".repeat(64)
        assertEquals(Reject.SIGNER, rejected(verify(facts = apk.copy(signerSha256 = setOf(other)), installedSigners = setOf(other))))
    }
    @Test fun `certificate equals the announced one but not the installed one`() =
        assertEquals(Reject.SIGNER, rejected(verify(installedSigners = setOf("e".repeat(64)))))
    @Test fun `no signer at all`() = assertEquals(Reject.SIGNER, rejected(verify(facts = apk.copy(signerSha256 = emptySet()))))
    @Test fun `unknown installed signer`() = assertEquals(Reject.SIGNER, rejected(verify(installedSigners = emptySet())))
    @Test fun `an extra signer next to ours is refused`() =
        assertEquals(Reject.SIGNER, rejected(verify(facts = apk.copy(signerSha256 = setOf(CERT, "f".repeat(64))))))
    @Test fun `signer hex case does not matter`() = assertEquals(Verdict.Ok, verify(facts = apk.copy(signerSha256 = setOf(CERT.uppercase()))))
    @Test fun `a rejection says that nothing was installed`() = assertTrue((verify(size = 1) as Verdict.Rejected).message.endsWith("nichts installiert."))
}

/** The manager end to end against a fake server: check rhythm, download, verification, and that a bad file never reaches the installer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateManagerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()

    @After fun stop() = runCatching { server.shutdown() }.let { }

    private class Prefs : UpdatePrefs {
        override var lastCheckAtMs = 0L
        override var lastJson: String? = null
        override var pendingCode = 0L
        override var lastSource: String? = null
        override var autoInstall = false
        override var autoRefusedCode = 0L
        override var quietAttempt: QuietAttempt? = null
        override var quietUpdatedCode = 0L
        var storageAvailable = true
        override fun recordQuietAttempt(attempt: QuietAttempt): Boolean {
            if (!storageAvailable) return false
            quietAttempt = attempt
            return true
        }

        override fun finishQuietAttempt(refused: Long?, updated: Long?) {
            quietAttempt = null
            if (refused != null) autoRefusedCode = refused
            if (updated != null) quietUpdatedCode = updated
        }
    }

    private class Inspector(
        var facts: ApkFacts? = ApkFacts("app.kiro", 700, setOf(CERT)),
        val installedCode: Long = 600,
    ) : ApkInspector {
        override fun inspect(file: File) = facts
        override val installedPackage = "app.kiro"
        override val installedVersionCode get() = installedCode
        override fun installedSigners() = setOf(CERT)
    }

    private class Installer : ApkInstaller {
        val installed = mutableListOf<File>()
        override fun install(file: File) { installed += file }
    }

    private class Quiet : QuietInstaller {
        var asked = false
        var committed = false
        var session = 41
        var known: Boolean? = null
        val abandoned = mutableListOf<Int>()
        var beforeCommit: () -> Unit = {}
        var atCommit: () -> Unit = {}
        override fun possible() = true
        override fun submitted(sessionId: Int) = known
        override fun abandon(sessionId: Int) { abandoned += sessionId }
        override suspend fun install(file: File, sha256: String, versionCode: Long, mayCommit: (Int) -> Boolean): Boolean? {
            assertEquals(sha(file.readBytes()), sha256)
            beforeCommit()
            if (!mayCommit(session)) return null
            atCommit()
            committed = true
            return !asked
        }
    }

    private class Network : QuietDownloadNetwork {
        @Volatile var allowed = true
        @Volatile var lost: (() -> Unit)? = null
        var beforeCall: () -> Unit = {}
        var binds = 0
        override fun eligible() = allowed
        override fun bind(client: DistHttp) = client.also { binds++ }
        override fun watch(onLost: () -> Unit): AutoCloseable {
            lost = onLost
            beforeCall()
            return AutoCloseable { lost = null }
        }
    }

    private val apkBytes = ByteArray(300_000) { (it % 251).toByte() }

    private fun latestJson(code: Long = 700, size: Long = apkBytes.size.toLong(), sha: String = sha(apkBytes)) =
        """{"versionName":"0.7.0","versionCode":$code,"apk":"kiro-v0.7.0.apk","size":$size,"sha256":"$sha","certSha256":"$CERT","notes":"neu"}"""

    @Volatile private var latest = latestJson()
    @Volatile private var beforeLatest: () -> Unit = {}
    private var apkBody: () -> MockResponse = { MockResponse().setBody(Buffer().write(apkBytes)) }
    private val hits = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile private var ownSource = true
    private var started = false

    private fun setup(
        scope: CoroutineScope, inspector: Inspector = Inspector(), prefs: UpdatePrefs = Prefs(), installer: Installer = Installer(),
        visible: Boolean = true, now: () -> Long = { 1_000_000L }, quiet: QuietInstaller? = null,
        network: Network = Network(), sourceVersion: () -> String = { "0" }, manualAllowed: () -> Boolean = { true },
        wakeNoticeSafe: () -> Boolean = { true },
    ): UpdateManager {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                hits += request.path!!
                return when (request.path) {
                    "/latest.json" -> { beforeLatest(); MockResponse().setBody(latest) }
                    "/kiro-v0.7.0.apk" -> apkBody()
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        if (!started) { server.start(); started = true }
        return UpdateManager(
            scope = scope, http = { DistHttp(OkHttpClient(), Dispatchers.IO) }, base = { if (ownSource) server.url("/") else null },
            prefs = prefs, inspector = inspector, installer = installer, dir = File(tmp.root, "update"),
            visible = { visible }, clock = now, io = kotlinx.coroutines.Dispatchers.IO,
            quiet = quiet, quietNetwork = { network }, sourceVersion = sourceVersion, manualAllowed = manualAllowed,
            wakeNoticeSafe = wakeNoticeSafe,
        ).also { env = Triple(inspector, prefs, installer) }
    }

    private var env: Triple<Inspector, UpdatePrefs, Installer>? = null
    private val installer get() = env!!.third
    private val prefs get() = env!!.second

    /** The manager talks to a real socket: wait until its state satisfies [done]. */
    private fun UpdateManager.awaitState(timeoutMs: Long = 10_000, done: (UpdateState) -> Boolean): UpdateState {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val s = state.value
            if (done(s)) return s
            Thread.sleep(20)
        }
        error("state never reached; stuck in ${state.value}")
    }

    /** A real scope on real threads: the manager talks to a real (fake) server, and the test waits for its state. */
    private fun testBlock(block: CoroutineScope.() -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try { scope.block() } finally { scope.cancel() }
    }

    @Test fun `a newer version is offered, not downloaded`() = testBlock {
        val m = setup(this)
        m.checkNow()
        val s = m.awaitState { it is UpdateState.Available }
        assertEquals("0.7.0", (s as UpdateState.Available).info.versionName)
        assertEquals("only latest.json was asked for", listOf("/latest.json"), hits)
        assertTrue(installer.installed.isEmpty())
        assertTrue("the rhythm is remembered", prefs.lastCheckAtMs > 0 && prefs.lastJson != null)
    }

    @Test fun `the same version says up to date`() = testBlock {
        latest = latestJson(code = 600)
        val m = setup(this)
        m.checkNow()
        assertEquals(UpdateState.UpToDate, m.awaitState { it is UpdateState.UpToDate })
    }

    @Test fun `opening the app checks immediately then at most once an hour`() = testBlock {
        var t = 10_000_000L
        val p = Prefs()
        val m = setup(this, prefs = p, now = { t })
        m.checkOnOpen()
        m.awaitState { it is UpdateState.Available }
        assertEquals(1, hits.count { it == "/latest.json" })
        t += UpdateManager.CHECK_INTERVAL_MS - 1
        m.checkOnOpen()
        Thread.sleep(300)
        assertEquals("59 min later: not again", 1, hits.count { it == "/latest.json" })
        t += 2
        m.checkOnOpen()
        val end = System.currentTimeMillis() + 5_000
        while (hits.count { it == "/latest.json" } < 2 && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals("after an hour: again", 2, hits.count { it == "/latest.json" })
    }

    @Test fun `automatic update downloads on open and commits only when idle`() = testBlock {
        val p = Prefs().also { it.autoInstall = true }
        val q = Quiet()
        val m = setup(this, prefs = p, quiet = q)
        m.checkOnOpen()
        m.awaitState { it is UpdateState.Ready }
        runBlocking { m.installQuietly(inUse = { true }) }
        assertFalse(q.committed)
        assertTrue(installer.installed.isEmpty())
        val end = System.currentTimeMillis() + 2000
        while (!q.committed && System.currentTimeMillis() < end) {
            runBlocking { m.installQuietly(inUse = { false }) }
            if (!q.committed) Thread.sleep(20)
        }
        assertTrue(q.committed)
        assertEquals(700L, p.quietAttempt?.versionCode)
        assertEquals(q.session, p.quietAttempt?.sessionId)
        m.quietStatus(701, q.session, success = false)
        m.quietStatus(700, q.session + 1, success = false)
        assertEquals("a stale callback cannot clear the attempt", 700L, p.quietAttempt?.versionCode)
        assertTrue(q.abandoned.isEmpty())
    }

    @Test fun `metered network does not download and the switch off stays manual`() = testBlock {
        val p = Prefs().also { it.autoInstall = true }
        val q = Quiet()
        val m = setup(this, prefs = p, quiet = q, network = Network().apply { allowed = false })
        m.checkOnOpen()
        val info = (m.awaitState { it is UpdateState.Available } as UpdateState.Available).info
        assertTrue(m.handledQuietly(info))
        p.autoInstall = false
        m.autoInstallChanged()
        assertFalse(m.handledQuietly(info))
        assertEquals(1, server.requestCount)
    }

    @Test fun `changing activity at commit defers and installer refusal falls back to asking`() = testBlock {
        val p = Prefs().also { it.autoInstall = true }
        val q = Quiet()
        stage(this, p)
        val m = setup(this, prefs = p, quiet = q)
        val info = (m.state.value as UpdateState.Ready).info // the process restarted with the staged file
        var active = false
        q.beforeCommit = { active = true }
        val result = runBlocking { m.installQuietly(inUse = { active }) }
        assertEquals(QuietJobResult.DEFERRED, result)
        assertTrue(retryQuietJob(result, eligible = m.quietlyReady(), onScreen = false))
        assertFalse(retryQuietJob(result, eligible = false, onScreen = false))
        assertFalse(retryQuietJob(result, eligible = true, onScreen = true))
        assertFalse(q.committed)
        assertNull(p.quietAttempt)
        assertEquals(0L, p.autoRefusedCode)
        active = false
        q.beforeCommit = {}
        q.asked = true
        runBlocking { m.installQuietly(inUse = { active }) }
        assertTrue(q.committed)
        assertEquals(700L, m.refusedCode.value)
        assertNull(p.quietAttempt)
        assertFalse(m.handledQuietly(info))
    }

    @Test fun `staged update is reverified after process restart`() = testBlock {
        val p = Prefs().also { it.autoInstall = true }
        val q = Quiet()
        val file = stage(this, p).file
        file.writeBytes(apkBytes.copyOf().also { it[0] = 23 })
        val m = setup(this, prefs = p, quiet = q, visible = false)
        assertTrue(m.state.value is UpdateState.Ready)
        runBlocking { m.installQuietly() }
        assertTrue(m.state.value is UpdateState.Failed)
        assertFalse(q.committed)
        assertFalse(file.exists())
    }

    private fun stage(scope: CoroutineScope, prefs: UpdatePrefs, sourceVersion: () -> String = { "0" }): UpdateState.Ready {
        val m = setup(scope, prefs = prefs, sourceVersion = sourceVersion)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.download()
        return m.awaitState { it is UpdateState.Ready } as UpdateState.Ready
    }

    @Test fun `revocation at commit does not submit the old Ready apk`() = testBlock {
        val p = Prefs().also { it.autoInstall = true }
        val q = Quiet()
        val m = setup(this, prefs = p, quiet = q)
        m.checkNow(); m.awaitState { it is UpdateState.Ready }
        q.beforeCommit = { ownSource = false }
        runBlocking { m.installQuietly(inUse = { false }) }
        assertFalse("revoked source must not reach commit", q.committed)
    }

    @Test fun `revoked source cannot restore Ready after restart`() = testBlock {
        val m = setup(this)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.download(); m.awaitState { it is UpdateState.Ready }
        val restarted = UpdateManager(this, { DistHttp(OkHttpClient()) }, { null }, prefs, Inspector(), installer, File(tmp.root, "update"))
        assertEquals(UpdateState.Idle, restarted.state.value)
    }

    @Test fun `opting out during an automatic body read cancels the call`() = testBlock {
        val p = Prefs().also { it.autoInstall = true }
        val big = ByteArray(1_500_000)
        latest = latestJson(size = big.size.toLong(), sha = sha(big))
        apkBody = { MockResponse().setBody(Buffer().write(big)).throttleBody(256 * 1024, 4, TimeUnit.SECONDS) }
        val m = setup(this, prefs = p, quiet = Quiet())
        m.checkOnOpen()
        m.awaitState { it is UpdateState.Downloading && it.bytes > 0 }
        p.autoInstall = false
        m.autoInstallChanged()
        assertTrue(m.awaitState(1_500) { it !is UpdateState.Downloading } is UpdateState.Available)
        assertTrue(File(tmp.root, "update").listFiles().orEmpty().isEmpty())
    }

    private fun deviceSettings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return Settings(ctx.getSharedPreferences("updater-test", Context.MODE_PRIVATE))
    }

    @Test fun `a revoke and re-enable on the same endpoint advances the binding across restart`() = testBlock {
        val p = deviceSettings()
        p.addServer("1", "https://example.invalid", "test")
        p.setUpdatesFrom("1", true)
        val ready = stage(this, p, sourceVersion = { p.updatesSourceRevision.toString() })
        assertTrue(ready.file.exists())
        p.setUpdatesFrom("1", false)
        p.setUpdatesFrom("1", true)
        val disk = deviceSettings()
        val m = setup(this, prefs = disk, sourceVersion = { disk.updatesSourceRevision.toString() })
        assertFalse(m.downloadAndInstall(ready.info))
        assertEquals(UpdateState.Idle, m.state.value)
        m.checkNow()
        val next = m.awaitState { it is UpdateState.Available } as UpdateState.Available
        assertTrue(next.info.source != ready.info.source)
        assertEquals(0L, disk.pendingCode)
    }

    @Test fun `revocation cancels the old download and its persisted offer`() = testBlock {
        val big = ByteArray(1_500_000)
        latest = latestJson(size = big.size.toLong(), sha = sha(big))
        apkBody = { MockResponse().setBody(Buffer().write(big)).throttleBody(256 * 1024, 4, TimeUnit.SECONDS) }
        val m = setup(this)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.download()
        val progress = m.awaitState { it is UpdateState.Downloading && it.bytes > 0 } as UpdateState.Downloading
        ownSource = false
        m.sourceChanged()
        assertEquals(UpdateState.Idle, m.state.value)
        assertNull(prefs.lastJson)
        assertFalse(m.downloadAndInstall(progress.info))
        val end = System.currentTimeMillis() + 1500
        val dir = File(tmp.root, "update")
        while (dir.listFiles().orEmpty().isNotEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test fun `a durable session is visible at commit and a missing session restores the manual path`() = testBlock {
        val p = deviceSettings().also { it.autoInstall = true }
        val ready = stage(this, p)
        val q = Quiet().also { it.known = true }
        val m = setup(this, prefs = p, quiet = q)
        q.atCommit = { assertEquals(QuietAttempt(700, q.session, 1_000_000L, ready.info.source!!), deviceSettings().quietAttempt) }
        runBlocking { m.installQuietly { false } }
        assertTrue(q.committed)
        assertFalse(m.downloadAndInstall(ready.info)) // do not open a second installer over a live session
        q.known = false
        val restored = setup(this, prefs = deviceSettings(), quiet = q)
        assertEquals(listOf(q.session), q.abandoned)
        assertNull(p.quietAttempt)
        assertEquals(700L, p.autoRefusedCode)
        assertFalse(restored.takeQuietlyUpdated())
        assertTrue(restored.downloadAndInstall(ready.info))
        awaitInstall()
        assertEquals(1, hits.count { it.endsWith(".apk") })
    }

    @Test fun `expired sessions fall back and late results cannot alter the next attempt for the same version`() = testBlock {
        var now = 1_000_000L
        val p = Prefs().also { it.autoInstall = true }
        stage(this, p)
        val q = Quiet().also { it.known = true }
        val first = setup(this, prefs = p, now = { now }, quiet = q)
        runBlocking { first.installQuietly { false } }
        val previous = p.quietAttempt!!
        now += UpdateManager.ATTEMPT_TIMEOUT_MS
        val restored = setup(this, prefs = p, now = { now }, quiet = q)
        assertNull(p.quietAttempt)
        assertEquals(700L, p.autoRefusedCode)
        q.session++
        restored.autoInstallChanged() // deliberate retry after the user re-enables it
        runBlocking { restored.installQuietly { false } }
        val current = p.quietAttempt!!
        for (success in listOf(false, true)) restored.quietStatus(700, previous.sessionId, success)
        assertEquals(current, p.quietAttempt)
        assertEquals(listOf(previous.sessionId), q.abandoned)
        restored.quietStatus(700, current.sessionId, success = false)
        assertNull(p.quietAttempt)
        assertEquals(700L, p.autoRefusedCode)
    }

    @Test fun `success is based on the installed build and its one-time notice is not the gate`() = testBlock {
        val p = Prefs().also { it.autoInstall = true }
        stage(this, p)
        val q = Quiet()
        val m = setup(this, prefs = p, quiet = q)
        runBlocking { m.installQuietly { false } }
        m.quietStatus(700, q.session, success = true)
        assertNotNull(p.quietAttempt) // a broadcast alone is not proof of the running build
        assertFalse(m.takeQuietlyUpdated())
        val installed = setup(this, inspector = Inspector(installedCode = 700), prefs = p, quiet = q)
        assertNull(p.quietAttempt)
        assertEquals(700L, p.quietUpdatedCode)
        assertTrue(installed.takeQuietlyUpdated())
        assertFalse(installed.takeQuietlyUpdated())
        assertTrue(q.abandoned.isEmpty())
    }

    @Test fun `a session cannot be committed if its attempt cannot be saved`() = testBlock {
        val p = Prefs().also { it.autoInstall = true; it.storageAvailable = false }
        stage(this, p)
        val q = Quiet()
        val m = setup(this, prefs = p, quiet = q)
        runBlocking { m.installQuietly { false } }
        assertFalse(q.committed)
        assertEquals(700L, p.autoRefusedCode)
        assertTrue(m.state.value is UpdateState.Ready)
    }

    @Test fun `manual Ready is queued behind a check but not admitted while locked`() = testBlock {
        val p = Prefs()
        val ready = stage(this, p)
        var unlocked = false
        val m = setup(this, prefs = p, manualAllowed = { unlocked })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        beforeLatest = { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
        try {
            m.checkNow()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(m.downloadAndInstall(ready.info))
            assertTrue(installer.installed.isEmpty())
            unlocked = true
            assertTrue("admitted behind the current check", m.downloadAndInstall(ready.info))
        } finally { release.countDown() }
        awaitInstall()
        assertEquals(1, hits.count { it.endsWith(".apk") })
    }

    @Test fun `network loss before the call prevents an automatic apk request`() = testBlock {
        val changed = CountDownLatch(1)
        val network = Network().apply { beforeCall = { allowed = false; changed.countDown() } }
        val m = setup(this, prefs = Prefs().also { it.autoInstall = true }, quiet = Quiet(), network = network)
        m.checkOnOpen()
        assertTrue(changed.await(5, TimeUnit.SECONDS))
        m.awaitState { it is UpdateState.Available }
        assertEquals(listOf("/latest.json"), hits.toList())
        assertEquals(0, network.binds)
    }

    @Test fun `network loss during a blocked read cancels the bound transfer but manual still works`() = testBlock {
        val p = Prefs().also { it.autoInstall = true }
        val network = Network()
        apkBody = { MockResponse().setBody(Buffer().write(apkBytes)).throttleBody(256 * 1024, 4, TimeUnit.SECONDS) }
        val m = setup(this, prefs = p, quiet = Quiet(), network = network)
        m.checkOnOpen()
        m.awaitState { it is UpdateState.Downloading && it.bytes > 0 }
        network.allowed = false
        network.lost!!.invoke()
        m.awaitState(1_500) { it is UpdateState.Available }
        assertNull(network.lost)
        apkBody = { MockResponse().setBody(Buffer().write(apkBytes)) }
        assertTrue(m.downloadAndInstall())
        awaitInstall()
        assertEquals(1, network.binds)
        assertEquals(2, hits.count { it.endsWith(".apk") })
    }

    @Test fun `losing the wake reopen notice during staging leaves Ready for a manual action`() = testBlock {
        val p = Prefs().also { it.autoInstall = true }
        val ready = stage(this, p)
        var canNotify = true
        val q = Quiet().also { it.beforeCommit = { canNotify = false } }
        val m = setup(this, prefs = p, quiet = q, wakeNoticeSafe = { canNotify })
        assertEquals(QuietJobResult.FINISHED, runBlocking { m.installQuietly { false } })
        assertFalse(q.committed)
        assertNull(p.quietAttempt)
        assertEquals(ready, m.state.value)
        assertFalse(m.handledQuietly(ready.info))
        assertTrue(m.downloadAndInstall(ready.info))
        awaitInstall()
    }

    private fun awaitInstall() {
        val end = System.currentTimeMillis() + 5_000
        while (installer.installed.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals(1, installer.installed.size)
    }

    @Test fun `the button asks again at once`() = testBlock {
        val p = Prefs().also { it.lastCheckAtMs = 1_000_000L }
        val m = setup(this, prefs = p)
        m.checkNow()
        m.awaitState { it is UpdateState.Available }
        assertEquals(1, hits.count { it == "/latest.json" })
    }

    @Test fun `a server that does not answer is silent on open and told by the button`() = testBlock {
        val m = setup(this)
        server.shutdown()
        m.checkOnOpen()
        Thread.sleep(500) // the quiet check has failed by now
        assertEquals("no message for the automatic check", UpdateState.Idle, m.state.value)
        m.checkNow()
        val s = m.awaitState { it is UpdateState.Failed }
        assertTrue((s as UpdateState.Failed).message.isNotBlank())
    }

    @Test fun `a broken latest json is no update`() = testBlock {
        latest = "<html>nope</html>"
        val m = setup(this)
        m.checkOnOpen()
        Thread.sleep(500)
        assertEquals(UpdateState.Idle, m.state.value)
        assertTrue(installer.installed.isEmpty())
    }

    @Test fun `download, checks, then the installer gets exactly the verified file`() = testBlock {
        val m = setup(this)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        m.awaitState { it is UpdateState.Ready }
        val end = System.currentTimeMillis() + 5_000
        while (installer.installed.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals(1, installer.installed.size)
        assertTrue(installer.installed.single().readBytes().contentEquals(apkBytes))
        assertEquals(700L, prefs.pendingCode)
    }

    private fun assertNeverInstalled(m: UpdateManager, expect: String) {
        val s = m.awaitState { it is UpdateState.Failed } as UpdateState.Failed
        assertTrue("message [${s.message}] should mention [$expect]", s.message.contains(expect))
        Thread.sleep(150)
        assertTrue("the installer was never called", installer.installed.isEmpty())
        assertEquals("no file stays on the phone", emptyList<String>(), File(tmp.root, "update").listFiles().orEmpty().map { it.name })
    }

    @Test fun `wrong hash - nothing is installed and the file is deleted`() = testBlock {
        latest = latestJson(sha = "0".repeat(64))
        val m = setup(this)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        assertNeverInstalled(m, "Prüfsumme")
    }

    @Test fun `announced size differs from the real file`() = testBlock {
        latest = latestJson(size = apkBytes.size - 10L)
        val m = setup(this)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        assertNeverInstalled(m, "Größe")
    }

    @Test fun `a server that sends more than announced is cut off`() = testBlock {
        apkBody = { MockResponse().setChunkedBody(Buffer().write(apkBytes + ByteArray(5000)), 8192) }
        val m = setup(this)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        assertNeverInstalled(m, "größer")
    }

    @Test fun `wrong package name`() = testBlock {
        val m = setup(this, inspector = Inspector(facts = ApkFacts("app.evil", 700, setOf(CERT))))
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        assertNeverInstalled(m, "anderen App")
    }

    @Test fun `wrong certificate`() = testBlock {
        val m = setup(this, inspector = Inspector(facts = ApkFacts("app.kiro", 700, setOf("9".repeat(64)))))
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        assertNeverInstalled(m, "Zertifikat")
    }

    @Test fun `file that is no apk`() = testBlock {
        val m = setup(this, inspector = Inspector(facts = null))
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        assertNeverInstalled(m, "keine lesbare App")
    }

    @Test fun `version code in the file differs from the announcement`() = testBlock {
        val m = setup(this, inspector = Inspector(facts = ApkFacts("app.kiro", 650, setOf(CERT))))
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        assertNeverInstalled(m, "Versionsnummer")
    }

    @Test fun `download 404 is a message, not a crash`() = testBlock {
        apkBody = { MockResponse().setResponseCode(404) }
        val m = setup(this)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        assertNeverInstalled(m, "nichts")
    }

    @Test fun `app not visible after the download - no install dialog from the background`() = testBlock {
        val m = setup(this, visible = false)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        m.awaitState { it is UpdateState.Ready }
        Thread.sleep(200)
        assertTrue("waits for the user's tap", installer.installed.isEmpty())
        m.install()
        val end = System.currentTimeMillis() + 5_000
        while (installer.installed.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals(1, installer.installed.size)
    }

    @Test fun `a file that was changed after the check is caught right before the install`() = testBlock {
        val m = setup(this, visible = false)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        val ready = m.awaitState { it is UpdateState.Ready } as UpdateState.Ready
        ready.file.appendBytes(byteArrayOf(1, 2, 3)) // somebody touched it
        m.install()
        m.awaitState { it is UpdateState.Failed }
        assertTrue(installer.installed.isEmpty())
        assertFalse(ready.file.exists())
    }

    @Test fun `cleanup removes leftovers but keeps a file that waits for its install`() = testBlock {
        val p = Prefs()
        val dir = stage(this, p).file.parentFile!!
        File(dir, "update-700.apk.part").writeText("x")
        val m = setup(this, prefs = p)
        m.cleanup(); Thread.sleep(300)
        assertEquals(listOf("update-700.apk"), dir.list()!!.toList())
        // the update got installed: installed code is now 700
        val m2 = UpdateManager(this, { DistHttp(OkHttpClient()) }, { server.url("/") }, p, Inspector(installedCode = 700), Installer(), dir, io = kotlinx.coroutines.Dispatchers.IO)
        m2.cleanup(); Thread.sleep(300)
        assertEquals(0, dir.list()!!.size)
        assertEquals(0L, p.pendingCode)
    }

    @Test fun `cancel during the download stops the transfer at once and leaves no file`() = testBlock {
        val big = ByteArray(1_500_000) { (it % 251).toByte() }
        latest = latestJson(size = big.size.toLong(), sha = sha(big))
        // about 2.4 s for the whole file: if cancel only took effect at the end, the state would stay "Downloading" that long
        apkBody = { MockResponse().setBody(Buffer().write(big)).throttleBody(64 * 1024, 100, TimeUnit.MILLISECONDS) }
        val m = setup(this)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.download()
        m.awaitState { it is UpdateState.Downloading && it.bytes > 0 }
        val t0 = System.nanoTime()
        m.cancel()
        val s = m.awaitState(2_000) { it !is UpdateState.Downloading }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("left Downloading in $ms ms", ms < 500)
        assertTrue("back to Available, not a failure: $s", s is UpdateState.Available)
        assertEquals("no .part and no apk stay", emptyList<String>(), File(tmp.root, "update").listFiles().orEmpty().map { it.name })
        Thread.sleep(300)
        assertTrue("nothing is written after the cancel", File(tmp.root, "update").listFiles().orEmpty().isEmpty())
        assertTrue(installer.installed.isEmpty())
    }

    @Test fun `checking again keeps a finished download at Ready and does not fetch the file again`() = testBlock {
        val m = setup(this, visible = false)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        val ready = m.awaitState { it is UpdateState.Ready } as UpdateState.Ready
        m.checkNow()
        m.awaitState { it !is UpdateState.Checking }
        assertEquals("still the same finished download", ready, m.state.value)
        assertEquals(2, hits.count { it == "/latest.json" })
        assertEquals("the apk was fetched once", 1, hits.count { it == "/kiro-v0.7.0.apk" })
        assertTrue(ready.file.isFile)
    }

    @Test fun `a Ready whose file is gone becomes Available again on the next check`() = testBlock {
        val m = setup(this, visible = false)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        val ready = m.awaitState { it is UpdateState.Ready } as UpdateState.Ready
        assertTrue(ready.file.delete())
        m.checkNow()
        assertTrue(m.awaitState { it !is UpdateState.Checking } is UpdateState.Available)
    }

    @Test fun `a newer version than the finished download replaces Ready`() = testBlock {
        val m = setup(this, visible = false)
        m.checkNow(); m.awaitState { it is UpdateState.Available }
        m.downloadAndInstall()
        m.awaitState { it is UpdateState.Ready }
        latest = latestJson(code = 701)
        m.checkNow()
        val s = m.awaitState { it !is UpdateState.Checking }
        assertEquals(701L, (s as UpdateState.Available).info.versionCode)
    }

    @Test fun `a hint found earlier survives a restart without asking the server`() = testBlock {
        val p = Prefs()
        setup(this, prefs = p).apply { checkNow(); awaitState { it is UpdateState.Available } }
        val total = hits.size
        val m = setup(this, prefs = p)
        assertTrue(m.state.value is UpdateState.Available)
        assertEquals(total, hits.size)
    }
}

/** The static server never redirects: the dist client refuses to follow one (nothing leaves for a host that was not asked for). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DistRedirectTest {
    private val server = MockWebServer()
    @After fun stop() = runCatching { server.shutdown() }.let { }

    @Test fun `the dist client does not follow redirects`() {
        val c = OkHttpClient().forDist()
        assertFalse(c.followRedirects)
        assertFalse(c.followSslRedirects)
    }

    @Test fun `a redirect is an error and the target is never asked`() {
        val elsewhere = MockWebServer().also { it.enqueue(MockResponse().setBody("{}")); it.start() }
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", elsewhere.url("/latest.json").toString()))
            server.start()
            val http = DistHttp(OkHttpClient().forDist(), Dispatchers.IO)
            try {
                runBlocking { http.text(server.url("/latest.json")) }
                fail("a redirect must not be followed")
            } catch (e: DistException) {
                assertTrue(e.message!!, e.message!!.contains("302"))
            }
            assertEquals(1, server.requestCount)
            assertEquals("the redirect target got no request", 0, elsewhere.requestCount)
        } finally {
            runCatching { elsewhere.shutdown() }
        }
    }
}
