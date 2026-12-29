package app.kiro.update

import app.kiro.dist.DistHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.MessageDigest

private fun real(name: String): String =
    GitHubReleaseParseTest::class.java.getResourceAsStream("/fixtures/real/$name")!!.bufferedReader().readText()

private const val OFFICIAL_CERT = "412cd4ce6fd52c0e7f1e37c11ca62e981a5e74094829abefeaf7515d16f6d94e"

/** The GitHub release JSON (REAL fixture from the public API, 2026-12-10) and the `latest.json` asset of that release (REAL, same format as the own server's). */
class GitHubReleaseParseTest {
    private val gh = GitHubReleases()

    @Test fun `the real release lists the apk and latest json among its assets`() {
        val r = gh.parse(real("github_release_latest.json"))!!
        assertEquals("v0.9.12", r.tag)
        assertEquals("https://github.com/Weltenwanderer1/kiro-app/releases/download/v0.9.12/latest.json", r.latestJson.toString())
        assertEquals("https://github.com/Weltenwanderer1/kiro-app/releases/download/v0.9.12/kiro-v0.9.12.apk", r.assets["kiro-v0.9.12.apk"].toString())
    }

    @Test fun `the real latest json asset is read like the own server's file`() {
        val i = UpdateParser.parse(real("github_release_asset_latest.json"))!!
        assertEquals("0.9.12", i.versionName)
        assertEquals(912L, i.versionCode)
        assertEquals("kiro-v0.9.12.apk", i.apk)
        assertEquals(60_315_825L, i.size)
        assertEquals("4436d08ce574c341b38fdcddaacc602d46bf26ed53f4068fdfc795f92299699e", i.sha256)
        assertEquals(OFFICIAL_CERT, i.certSha256)
        assertTrue(UpdateDecision.of(911, i) is UpdateCheck.Available)
        assertEquals(UpdateCheck.UpToDate, UpdateDecision.of(912, i))
    }

    @Test fun `the api address is the one of the spec`() {
        assertEquals("https://api.github.com/repos/Weltenwanderer1/kiro-app/releases/latest", gh.latestUrl().toString())
    }

    private fun release(tag: String = "v1.0.0", draft: Boolean = false, pre: Boolean = false, assets: String) =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$pre,"assets":[$assets]}"""

    private fun asset(name: String, url: String) = """{"name":"$name","browser_download_url":"$url"}"""
    private val base = "https://github.com/Weltenwanderer1/kiro-app/releases/download/v1.0.0"

    @Test fun `a draft or a pre-release is never offered`() {
        val a = asset("latest.json", "$base/latest.json")
        assertNull(gh.parse(release(draft = true, assets = a)))
        assertNull(gh.parse(release(pre = true, assets = a)))
        assertNotNull(gh.parse(release(assets = a)))
    }

    @Test fun `broken answers are no release`() {
        for (bad in listOf("", "not json", "[]", "{}", """{"tag_name":"v1.0.0"}""", """{"tag_name":"v1.0.0","assets":[]}""", """{"tag_name":"; rm","assets":[]}""")) {
            assertNull("[$bad]", gh.parse(bad))
        }
    }

    @Test fun `an asset address that is not this repository's download path is dropped, never repaired`() {
        val evil = listOf(
            "http://github.com/Weltenwanderer1/kiro-app/releases/download/v1.0.0/latest.json", // clear text
            "https://evil.example/Weltenwanderer1/kiro-app/releases/download/v1.0.0/latest.json", // other host
            "https://github.com/someone-else/kiro-app/releases/download/v1.0.0/latest.json", // other repository
            "https://github.com/Weltenwanderer1/kiro-app/releases/download/v9.9.9/latest.json", // other release
            "https://github.com/Weltenwanderer1/kiro-app/releases/download/v1.0.0/latest.json?x=1",
            "https://github.com:8443/Weltenwanderer1/kiro-app/releases/download/v1.0.0/latest.json",
            "https://github.com/Weltenwanderer1/kiro-app/releases/download/v1.0.0/../v0/latest.json",
            "https://objects.githubusercontent.com/x/latest.json",
        )
        for (u in evil) assertNull(u, gh.parse(release(assets = asset("latest.json", u))))
    }

    @Test fun `only latest json and plain apk names are kept`() {
        val r = gh.parse(
            release(
                assets = listOf(
                    asset("latest.json", "$base/latest.json"), asset("kiro-v1.0.0.apk", "$base/kiro-v1.0.0.apk"),
                    asset("source.zip", "$base/source.zip"), asset("../x.apk", "$base/x.apk"),
                ).joinToString(","),
            ),
        )!!
        assertEquals(setOf("latest.json", "kiro-v1.0.0.apk"), r.assets.keys)
    }

    @Test fun `a stored apk address is only used again if it is still this repository's release asset`() {
        val ok = "$base/kiro-v1.0.0.apk"
        assertEquals(ok, gh.validApkUrl(ok, "kiro-v1.0.0.apk").toString())
        assertNull(gh.validApkUrl("http://github.com/Weltenwanderer1/kiro-app/releases/download/v1.0.0/kiro-v1.0.0.apk", "kiro-v1.0.0.apk"))
        assertNull(gh.validApkUrl("https://evil.example/Weltenwanderer1/kiro-app/releases/download/v1.0.0/kiro-v1.0.0.apk", "kiro-v1.0.0.apk"))
        assertNull(gh.validApkUrl("https://github.com/Weltenwanderer1/kiro-app/releases/download/v1.0.0/other.apk", "kiro-v1.0.0.apk"))
        assertNull(gh.validApkUrl(null, "kiro-v1.0.0.apk"))
        assertNull(gh.validApkUrl("garbage", "kiro-v1.0.0.apk"))
    }

    @Test fun `only github hosts over https are allowed at every hop`() {
        for (u in listOf("https://api.github.com/x", "https://github.com/x", "https://objects.githubusercontent.com/x", "https://release-assets.githubusercontent.com/x")) {
            assertTrue(u, GitHubReleases.hostAllowed(u.toHttpUrl()))
        }
        for (u in listOf("http://api.github.com/x", "https://evil.example/x", "https://github.com.evil.example/x", "https://notgithub.com/x", "https://githubusercontent.com/x", "http://github.com/x")) {
            assertFalse(u, GitHubReleases.hostAllowed(u.toHttpUrl()))
        }
    }
}

/** The guard on GitHub's client: a redirect that leaves GitHub is refused, and the request is never made. */
class GitHubGuardTest {
    private val server = MockWebServer()
    @After fun stop() = runCatching { server.shutdown() }.let { }

    @Test fun `a request to another host is refused before it is sent`() {
        server.start()
        val client = OkHttpClient().forGitHub()
        try {
            client.newCall(okhttp3.Request.Builder().url(server.url("/x")).build()).execute().close()
            org.junit.Assert.fail("a local address is not a GitHub address")
        } catch (e: IOException) {
            assertEquals("not a GitHub address", e.message)
        }
        assertEquals(0, server.requestCount)
    }
}

/** The manager with the two sources: own server first, GitHub when it does not answer; the same checks for both. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateSourceTest {
    @get:Rule val tmp = TemporaryFolder()
    private val own = MockWebServer()
    private val github = MockWebServer()

    @After fun stop() {
        runCatching { own.shutdown() }
        runCatching { github.shutdown() }
    }

    private class Prefs : UpdatePrefs {
        override var lastCheckAtMs = 0L
        override var lastJson: String? = null
        override var pendingCode = 0L
        override var lastSource: String? = null
        override var lastApkUrl: String? = null
    }

    private class Inspector(var facts: ApkFacts? = ApkFacts("app.kiro", 1000, setOf(OFFICIAL_CERT)), val code: Long = 912) : ApkInspector {
        override fun inspect(file: File) = facts
        override val installedPackage = "app.kiro"
        override val installedVersionCode get() = code
        override fun installedSigners() = setOf(OFFICIAL_CERT)
    }

    private class Installer : ApkInstaller {
        val installed = mutableListOf<File>()
        override fun install(file: File) { installed += file }
    }

    private val repo = "owner/app"
    private val apkBytes = ByteArray(200_000) { (it % 241).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun latest(name: String, code: Long, bytes: ByteArray = apkBytes, size: Long = bytes.size.toLong(), cert: String = OFFICIAL_CERT, sha: String = sha(bytes)) =
        """{"versionName":"$name","versionCode":$code,"apk":"kiro-v$name.apk","size":$size,"sha256":"$sha","certSha256":"$cert","notes":"notes of $name"}"""

    // What each side serves.
    private var ownLatest: (() -> MockResponse)? = null
    private var ghLatest = latest("0.10.0", 1000)
    private var ghApkBody: () -> MockResponse = { MockResponse().setBody(Buffer().write(apkBytes)) }
    private var ghDraft = false
    private val ghHits = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val ownHits = java.util.Collections.synchronizedList(mutableListOf<String>())

    private fun gitHubSource(): GitHubReleases = GitHubReleases(repo = repo, apiBase = github.url("/"), downloadBase = github.url("/"))

    private fun start() {
        own.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                ownHits += request.path!!
                return if (request.path == "/latest.json" && ownLatest != null) ownLatest!!() else MockResponse().setResponseCode(404)
            }
        }
        github.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                ghHits += request.path!!
                val root = github.url("/").toString().trimEnd('/')
                return when (request.path) {
                    "/repos/$repo/releases/latest" -> MockResponse().setBody(
                        """{"tag_name":"v0.10.0","draft":$ghDraft,"prerelease":false,"assets":[
                            {"name":"kiro-v0.10.0.apk","browser_download_url":"$root/$repo/releases/download/v0.10.0/kiro-v0.10.0.apk"},
                            {"name":"latest.json","browser_download_url":"$root/$repo/releases/download/v0.10.0/latest.json"}]}""",
                    )
                    "/$repo/releases/download/v0.10.0/latest.json" -> MockResponse().setBody(ghLatest)
                    "/$repo/releases/download/v0.10.0/kiro-v0.10.0.apk" -> ghApkBody()
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        own.start()
        github.start()
    }

    private lateinit var prefs: Prefs
    private lateinit var installer: Installer

    private fun manager(scope: CoroutineScope, inspector: Inspector = Inspector(), withOwn: Boolean = true, ownUrl: HttpUrl? = null): UpdateManager {
        start()
        prefs = Prefs()
        installer = Installer()
        val client = OkHttpClient()
        return UpdateManager(
            scope = scope, http = { DistHttp(client, Dispatchers.IO) }, base = { if (withOwn) (ownUrl ?: own.url("/")) else null },
            prefs = prefs, inspector = inspector, installer = installer, dir = File(tmp.root, "update"),
            visible = { true }, clock = { 1_000_000L }, io = Dispatchers.IO,
            github = gitHubSource(), githubHttp = { DistHttp(client, Dispatchers.IO) },
        )
    }

    private fun UpdateManager.await(ms: Long = 15_000, done: (UpdateState) -> Boolean): UpdateState {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            val s = state.value
            if (done(s)) return s
            Thread.sleep(20)
        }
        error("state never reached; stuck in ${state.value}")
    }

    private fun block(body: CoroutineScope.() -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try { scope.body() } finally { scope.cancel() }
    }

    @Test fun `without an own server the GitHub release is offered`() = block {
        val m = manager(this, withOwn = false)
        m.checkNow()
        val s = m.await { it is UpdateState.Available } as UpdateState.Available
        assertEquals("0.10.0", s.info.versionName)
        assertEquals(UpdateOrigin.GITHUB, s.info.origin)
        assertEquals("${github.url("/").toString().trimEnd('/')}/$repo/releases/download/v0.10.0/kiro-v0.10.0.apk", s.info.apkUrl)
        assertEquals(listOf("/repos/$repo/releases/latest", "/$repo/releases/download/v0.10.0/latest.json"), ghHits.toList())
        assertTrue(installer.installed.isEmpty())
        assertEquals(s.info.apkUrl, prefs.lastApkUrl)
    }

    @Test fun `the own server wins when it answers, GitHub is not even asked`() = block {
        ownLatest = { MockResponse().setBody(latest("0.9.13", 913)) }
        val m = manager(this)
        m.checkNow()
        val s = m.await { it is UpdateState.Available } as UpdateState.Available
        assertEquals("0.9.13", s.info.versionName)
        assertEquals(UpdateOrigin.OWN_SERVER, s.info.origin)
        assertTrue("GitHub was not asked: $ghHits", ghHits.isEmpty())
        assertNull(prefs.lastApkUrl)
    }

    @Test fun `an own server that does not know latest json falls back to GitHub`() = block {
        ownLatest = null // 404
        val m = manager(this)
        m.checkNow()
        val s = m.await { it is UpdateState.Available } as UpdateState.Available
        assertEquals(UpdateOrigin.GITHUB, s.info.origin)
        assertEquals(listOf("/latest.json"), ownHits.toList())
    }

    @Test fun `an own server with garbage on that port falls back to GitHub`() = block {
        ownLatest = { MockResponse().setBody("<html>welcome</html>") }
        val m = manager(this)
        m.checkNow()
        assertEquals(UpdateOrigin.GITHUB, (m.await { it is UpdateState.Available } as UpdateState.Available).info.origin)
    }

    @Test fun `an own server that is down falls back to GitHub`() = block {
        val dead = MockWebServer().also { it.start() }
        val url = dead.url("/")
        dead.shutdown()
        val m = manager(this, ownUrl = url)
        m.checkNow()
        assertEquals(UpdateOrigin.GITHUB, (m.await { it is UpdateState.Available } as UpdateState.Available).info.origin)
    }

    @Test fun `GitHub download, all checks, then exactly the verified file goes to the installer`() = block {
        val m = manager(this, withOwn = false)
        m.checkNow(); m.await { it is UpdateState.Available }
        m.downloadAndInstall()
        m.await { it is UpdateState.Ready }
        Thread.sleep(300)
        assertEquals(1, installer.installed.size)
        assertEquals(sha(apkBytes), sha(installer.installed.single().readBytes()))
        assertTrue(ghHits.contains("/$repo/releases/download/v0.10.0/kiro-v0.10.0.apk"))
        assertTrue("the own server was never asked for the file: $ownHits", ownHits.isEmpty())
    }

    @Test fun `GitHub apk with a wrong checksum is rejected and nothing is installed`() = block {
        ghLatest = latest("0.10.0", 1000, sha = "b".repeat(64))
        val m = manager(this, withOwn = false)
        m.checkNow(); m.await { it is UpdateState.Available }
        m.downloadAndInstall()
        val s = m.await { it is UpdateState.Failed } as UpdateState.Failed
        assertTrue(s.message, s.message.isNotBlank())
        assertTrue(installer.installed.isEmpty())
        assertEquals(emptyList<File>(), File(tmp.root, "update").listFiles().orEmpty().filter { it.name.endsWith(".apk") })
    }

    @Test fun `GitHub apk signed with another certificate is rejected and nothing is installed`() = block {
        val m = manager(this, inspector = Inspector(facts = ApkFacts("app.kiro", 1000, setOf("9".repeat(64)))), withOwn = false)
        m.checkNow(); m.await { it is UpdateState.Available }
        m.downloadAndInstall()
        assertTrue(m.await { it is UpdateState.Failed } is UpdateState.Failed)
        assertTrue(installer.installed.isEmpty())
    }

    @Test fun `a certificate announced in the GitHub json that is not ours is rejected even if the file matches the announcement`() = block {
        val foreign = "7".repeat(64)
        ghLatest = latest("0.10.0", 1000, cert = foreign)
        val m = manager(this, inspector = Inspector(facts = ApkFacts("app.kiro", 1000, setOf(foreign))), withOwn = false)
        m.checkNow(); m.await { it is UpdateState.Available }
        m.downloadAndInstall()
        assertTrue(m.await { it is UpdateState.Failed } is UpdateState.Failed)
        assertTrue(installer.installed.isEmpty())
    }

    @Test fun `GitHub apk bigger than announced is cut off`() = block {
        ghApkBody = { MockResponse().setBody(Buffer().write(apkBytes + ByteArray(5_000))) }
        val m = manager(this, withOwn = false)
        m.checkNow(); m.await { it is UpdateState.Available }
        m.downloadAndInstall()
        assertTrue(m.await { it is UpdateState.Failed } is UpdateState.Failed)
        assertTrue(installer.installed.isEmpty())
    }

    @Test fun `a draft release is no update`() = block {
        ghDraft = true
        val m = manager(this, withOwn = false)
        m.checkNow()
        val s = m.await { it is UpdateState.Failed || it is UpdateState.Available }
        assertTrue(s.toString(), s is UpdateState.Failed)
    }

    @Test fun `the same version on GitHub says up to date`() = block {
        ghLatest = latest("0.10.0", 912)
        val m = manager(this, withOwn = false)
        m.checkNow()
        assertEquals(UpdateState.UpToDate, m.await { it is UpdateState.UpToDate })
    }

    @Test fun `a hint from GitHub survives a restart with its apk address`() = block {
        val m = manager(this, withOwn = false)
        m.checkNow(); m.await { it is UpdateState.Available }
        val again = UpdateManager(
            scope = this, http = { DistHttp(OkHttpClient(), Dispatchers.IO) }, base = { null }, prefs = prefs, inspector = Inspector(), installer = installer,
            dir = File(tmp.root, "update"), github = gitHubSource(), githubHttp = { DistHttp(OkHttpClient(), Dispatchers.IO) },
        )
        val s = again.state.value as UpdateState.Available
        assertEquals(UpdateOrigin.GITHUB, s.info.origin)
        assertNotNull(s.info.apkUrl)
    }

    @Test fun `a stored apk address that was tampered with is not used`() = block {
        val m = manager(this, withOwn = false)
        m.checkNow(); m.await { it is UpdateState.Available }
        prefs.lastApkUrl = "https://evil.example/kiro-v0.10.0.apk"
        val again = UpdateManager(
            scope = this, http = { DistHttp(OkHttpClient(), Dispatchers.IO) }, base = { null }, prefs = prefs, inspector = Inspector(), installer = installer,
            dir = File(tmp.root, "update"), github = gitHubSource(), githubHttp = { DistHttp(OkHttpClient(), Dispatchers.IO) },
        )
        assertFalse(again.downloadAndInstall())
        assertEquals("no cached offer without a valid asset address", UpdateState.Idle, again.state.value)
        assertTrue(installer.installed.isEmpty())
    }
}
