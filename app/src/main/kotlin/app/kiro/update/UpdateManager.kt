package app.kiro.update

import app.kiro.i18n.Lang
import app.kiro.R
import app.kiro.dist.DistException
import app.kiro.dist.DistHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** What the settings (and the "Neue Version" dialog) show about updates. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val bytes: Long) : UpdateState
    data class Verifying(val info: UpdateInfo) : UpdateState

    /** Downloaded and through the whole chain; waiting for the user's tap and Android's own install dialog. */
    data class Ready(val info: UpdateInfo, val file: File) : UpdateState

    /** [info]: set when the failure belongs to a known update (the user may try again). */
    data class Failed(val message: String, val info: UpdateInfo? = null) : UpdateState
}

/** What the manager keeps between app starts (non-secret). */
interface UpdatePrefs {
    var lastCheckAtMs: Long

    /** The last valid `latest.json`, so a "Neue Version" hint survives a restart without asking the server again. */
    var lastJson: String?

    /** Version code of the file that was handed to the installer; once the installed code is that high, the file goes. */
    var pendingCode: Long

    /** The https address of the APK of a GitHub release that [lastJson] came with (null for the own server's file). */
    var lastApkUrl: String?
        get() = null
        set(@Suppress("UNUSED_PARAMETER") value) {}
}

/** The two things the package manager knows. */
interface ApkInspector {
    /** Null when the file cannot be read as an APK. Never throws. */
    fun inspect(file: File): ApkFacts?
    val installedPackage: String
    val installedVersionCode: Long

    /** Lower-case hex SHA-256 of the installed app's signing certificates; empty if unknown. */
    fun installedSigners(): Set<String>
}

/** Hands a finished, verified file to the system installer (Android asks the user). */
fun interface ApkInstaller {
    fun install(file: File)
}

/**
 * Updates inside the app: asks `latest.json` of the home server, downloads on request only, checks the whole chain
 * ([UpdateVerifier]) and hands the file to Android's installer. Never installs by itself, never downloads in the background.
 * A check at start is quiet: a server that cannot be reached is not a message.
 */
class UpdateManager(
    private val scope: CoroutineScope,
    private val http: () -> DistHttp,
    private val base: () -> HttpUrl?,
    private val prefs: UpdatePrefs,
    private val inspector: ApkInspector,
    private val installer: ApkInstaller,
    private val dir: File,
    /** The app is on screen: only then the installer is started by itself after a download (Android refuses it from the background). */
    private val visible: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val minIntervalMs: Long = CHECK_INTERVAL_MS,
    /** 0.10: the GitHub releases of the app, asked when the own server does not answer (or there is none). Null = own server only. */
    private val github: GitHubReleases? = null,
    private val githubHttp: () -> DistHttp = http,
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _lastCheck = MutableStateFlow(prefs.lastCheckAtMs.takeIf { it > 0 })
    /** When the server last answered with a usable file (epoch ms); null = never. */
    val lastCheckAtMs: StateFlow<Long?> = _lastCheck.asStateFlow()

    private var job: Job? = null
    private var installWhenReady = false

    init {
        // A hint that was found earlier is shown again without asking the server. One that came from GitHub brings its APK address
        // back from the settings, if that is still an address of the repository's releases.
        val stored = prefs.lastJson?.let(UpdateParser::parse)?.let { i ->
            val gh = github?.validApkUrl(prefs.lastApkUrl, i.apk)
            if (gh != null) i.copy(origin = UpdateOrigin.GITHUB, apkUrl = gh.toString()) else i
        }
        UpdateDecision.of(inspector.installedVersionCode, stored).let { c ->
            if (c is UpdateCheck.Available) _state.value = UpdateState.Available(c.info)
        }
    }

    /** At most every [minIntervalMs]; quiet on failure. Called when the app opens. */
    fun checkOnOpen() {
        val last = prefs.lastCheckAtMs
        if (last > 0 && clock() - last in 0 until minIntervalMs) return
        check(manual = false)
    }

    /** The button in the settings: always asks, and says what happened. */
    fun checkNow() = check(manual = true)

    private fun check(manual: Boolean) {
        if (busy()) return
        val url = base()?.let { app.kiro.dist.DistEndpoint.latest(it) }
        if (url == null && github == null) {
            if (manual) _state.value = UpdateState.Failed(Lang.s(R.string.sys_update_bad_address))
            return
        }
        val before = _state.value
        if (manual) _state.value = UpdateState.Checking
        job = scope.launch {
            try {
                val found = find(url)
                val text = found.text
                val info = found.info
                when (val c = UpdateDecision.of(inspector.installedVersionCode, info)) {
                    is UpdateCheck.Available -> {
                        stamp(text, c.info)
                        // The same version is already downloaded and checked: stay at "Ready", do not fetch 57 MB again.
                        val kept = (before as? UpdateState.Ready)?.takeIf { it.info.versionCode == c.info.versionCode && stillValid(it) }
                        _state.value = kept ?: UpdateState.Available(c.info)
                    }
                    UpdateCheck.UpToDate -> {
                        stamp(text, info)
                        _state.value = UpdateState.UpToDate
                    }
                    UpdateCheck.Unusable ->
                        _state.value = if (manual) UpdateState.Failed(Lang.s(R.string.sys_update_no_version)) else before.quiet()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DistException) {
                _state.value = if (manual) UpdateState.Failed(e.message ?: Lang.s(R.string.sys_update_check_failed)) else before.quiet()
            } catch (e: Exception) {
                _state.value = if (manual) UpdateState.Failed(Lang.s(R.string.sys_update_check_failed)) else before.quiet()
            }
        }
    }

    private class Found(val text: String, val info: UpdateInfo?)

    /**
     * What is announced: the own server's `latest.json` when it answers with a usable one (within [OWN_PROBE_MS], so a stranger's
     * server with nothing on that port costs no time), otherwise the latest GitHub release (its `latest.json` asset, and the APK
     * among the assets). Without GitHub configured only the own server counts and its failures are the caller's, as before 0.10.
     */
    private suspend fun find(ownUrl: HttpUrl?): Found {
        val gh = github
        if (gh == null) {
            val text = http().text(ownUrl!!, MAX_JSON)
            return Found(text, UpdateParser.parse(text))
        }
        if (ownUrl != null) {
            try {
                val text = withTimeoutOrNull(OWN_PROBE_MS) { http().text(ownUrl, MAX_JSON) }
                val info = text?.let(UpdateParser::parse)
                if (text != null && info != null) return Found(text, info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not reachable (or not ours): GitHub is the other source.
            }
        }
        val client = githubHttp()
        val release = gh.parse(client.text(gh.latestUrl(), MAX_API)) ?: return Found("", null)
        val jsonUrl = release.latestJson ?: return Found("", null)
        val text = client.text(jsonUrl, MAX_JSON)
        val info = UpdateParser.parse(text) ?: return Found(text, null)
        // The APK must be an asset of this very release; the file name comes from the (checked) latest.json.
        val apkUrl = release.assets[info.apk] ?: return Found(text, null)
        return Found(text, info.copy(origin = UpdateOrigin.GITHUB, apkUrl = apkUrl.toString()))
    }

    /** The file of a "Ready" is still there in the announced size (the full chain runs again right before the install anyway). */
    private suspend fun stillValid(r: UpdateState.Ready): Boolean = withContext(io) { r.file.isFile && r.file.length() == r.info.size }

    /** A quiet failure leaves the state as it was (a transient "Checking" never stays). */
    private fun UpdateState.quiet(): UpdateState = if (this is UpdateState.Checking) UpdateState.Idle else this

    private fun stamp(json: String, info: UpdateInfo?) {
        val now = clock()
        prefs.lastCheckAtMs = now
        prefs.lastJson = json
        prefs.lastApkUrl = info?.takeIf { it.origin == UpdateOrigin.GITHUB }?.apkUrl
        _lastCheck.value = now
    }

    /** A quiet check keeps the state at "Idle" while it runs: the job itself says whether something is under way. */
    private fun busy() = job?.isActive == true || _state.value.let { it is UpdateState.Checking || it is UpdateState.Downloading || it is UpdateState.Verifying }

    /** "Laden & installieren": download, verify, then (if the app is still on screen) hand over to Android's installer. */
    fun downloadAndInstall() = download(installAfter = true)

    /** Only downloads and verifies; the install button comes afterwards. */
    fun download(installAfter: Boolean = false) {
        if (busy()) return
        val info = when (val s = _state.value) {
            is UpdateState.Available -> s.info
            is UpdateState.Failed -> s.info
            is UpdateState.Ready -> {
                if (installAfter) install()
                return
            }
            else -> null
        } ?: return
        val fromGitHub = info.origin == UpdateOrigin.GITHUB
        val url = if (fromGitHub) github?.validApkUrl(info.apkUrl, info.apk) else base()?.let { app.kiro.dist.DistEndpoint.apk(it, info.apk) }
        if (url == null) {
            _state.value = UpdateState.Failed(Lang.s(R.string.sys_update_bad_address), info)
            return
        }
        installWhenReady = installAfter
        _state.value = UpdateState.Downloading(info, 0)
        job = scope.launch {
            val part = File(dir, "update-${info.versionCode}.apk.part")
            val apk = File(dir, "update-${info.versionCode}.apk")
            try {
                withContext(io) {
                    dir.mkdirs()
                    clearDir()
                }
                val digest = MessageDigest.getInstance("SHA-256")
                val written = (if (fromGitHub) githubHttp() else http()).open(url) { r ->
                    val declared = r.body.contentLength()
                    if (declared >= 0 && declared != info.size) throw DistException(Lang.s(R.string.sys_update_reject_size))
                    var total = 0L
                    var lastReport = 0L
                    r.body.byteStream().use { input ->
                        part.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                // More than announced: stop at once, nothing more is written to the phone.
                                if (total > info.size) throw DistException(Lang.s(R.string.sys_update_too_big))
                                digest.update(buf, 0, n)
                                out.write(buf, 0, n)
                                if (total - lastReport >= REPORT_EVERY) {
                                    lastReport = total
                                    _state.value = UpdateState.Downloading(info, total)
                                }
                            }
                        }
                    }
                    total
                }
                ensureActive()
                _state.value = UpdateState.Verifying(info)
                val sha = digest.digest().toHex()
                val verdict = withContext(io) {
                    if (!part.renameTo(apk)) throw IOException("rename")
                    verify(info, apk, written, sha)
                }
                when (verdict) {
                    Verdict.Ok -> {
                        prefs.pendingCode = info.versionCode
                        _state.value = UpdateState.Ready(info, apk)
                        if (installWhenReady && visible()) install()
                    }
                    is Verdict.Rejected -> {
                        withContext(io) { apk.delete() }
                        _state.value = UpdateState.Failed(verdict.message, info)
                    }
                }
            } catch (e: CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable) { runCatching { part.delete(); apk.delete() } }
                _state.value = UpdateState.Available(info)
                throw e
            } catch (e: DistException) {
                withContext(kotlinx.coroutines.NonCancellable) { runCatching { part.delete(); apk.delete() } }
                // A user's cancel closes the connection: the read that fails because of it is no failure.
                _state.value = if (isActive) UpdateState.Failed(e.message ?: Lang.s(R.string.sys_update_download_failed), info) else UpdateState.Available(info)
            } catch (e: Exception) {
                withContext(kotlinx.coroutines.NonCancellable) { runCatching { part.delete(); apk.delete() } }
                _state.value = if (isActive) UpdateState.Failed(Lang.s(R.string.sys_update_download_failed), info) else UpdateState.Available(info)
            }
        }
    }

    /** Aborts a download in progress; the partial file is deleted. */
    fun cancel() {
        val s = _state.value
        if (s is UpdateState.Downloading) job?.cancel()
    }

    /**
     * Hands the verified file to Android. Everything is checked once more right before: the file sits in the app's private cache,
     * but "the same file I checked" is cheap to prove (a few hundred ms) and closes the gap completely.
     */
    fun install() {
        val s = _state.value as? UpdateState.Ready ?: return
        installWhenReady = false
        scope.launch {
            try {
                val verdict = withContext(io) {
                    if (!s.file.exists()) return@withContext Verdict.Rejected(Reject.UNREADABLE, Lang.s(R.string.sys_update_file_gone))
                    verify(s.info, s.file, s.file.length(), hashOf(s.file))
                }
                when (verdict) {
                    Verdict.Ok -> installer.install(s.file)
                    is Verdict.Rejected -> {
                        withContext(io) { runCatching { s.file.delete() } }
                        _state.value = UpdateState.Failed(verdict.message, s.info)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = UpdateState.Failed(Lang.s(R.string.sys_update_install_failed), s.info)
            }
        }
    }

    private fun verify(info: UpdateInfo, file: File, size: Long, sha: String): Verdict = UpdateVerifier.verify(
        info = info,
        actualSize = size,
        actualSha256 = sha,
        apk = inspector.inspect(file),
        installedPackage = inspector.installedPackage,
        installedVersionCode = inspector.installedVersionCode,
        installedSigners = inspector.installedSigners(),
    )

    /** At app start, off the main thread: leftovers of a finished or aborted update go. A file waiting for its install stays. */
    fun cleanup() {
        scope.launch(io) {
            runCatching {
                val files = dir.listFiles().orEmpty()
                files.filter { it.name.endsWith(".part") }.forEach { it.delete() }
                val pending = prefs.pendingCode
                if (pending == 0L || inspector.installedVersionCode >= pending) {
                    files.forEach { it.delete() }
                    prefs.pendingCode = 0
                }
            }
        }
    }

    private fun clearDir() {
        dir.listFiles().orEmpty().forEach { runCatching { it.delete() } }
    }

    private fun hashOf(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().toHex()
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    companion object {
        const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        private const val MAX_JSON = 64L * 1024
        private const val MAX_API = 512L * 1024
        const val OWN_PROBE_MS = 6_000L
        private const val REPORT_EVERY = 256L * 1024
    }
}
