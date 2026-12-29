package app.kiro.update

import app.kiro.i18n.Lang
import app.kiro.R
import app.kiro.dist.DistException
import app.kiro.dist.DistEndpoint
import app.kiro.dist.DistHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
    /** [quiet]: started by the app itself (0.16); no window on top of the chat, only the settings show it. */
    data class Downloading(val info: UpdateInfo, val bytes: Long, val quiet: Boolean = false) : UpdateState
    data class Verifying(val info: UpdateInfo, val quiet: Boolean = false) : UpdateState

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

    var lastSource: String?
    fun saveAnnouncement(source: String?, json: String?, apkUrl: String?, checkedAt: Long, readyCode: Long) {
        lastSource = source
        lastJson = json
        lastApkUrl = apkUrl
        lastCheckAtMs = checkedAt
        pendingCode = readyCode
    }

    /** "Install updates automatically" (0.16). */
    val autoInstall: Boolean get() = false

    /** The version that did not go in by itself (refused, failed, or Android wants to ask): it is offered with the dialog instead. */
    var autoRefusedCode: Long
        get() = 0
        set(@Suppress("UNUSED_PARAMETER") value) {}

    val legacyQuietCode: Long get() = 0
    val quietAttempt: QuietAttempt? get() = null
    /** Must be durable before submitting the session. Failure to save prevents submission. */
    fun recordQuietAttempt(attempt: QuietAttempt): Boolean = false
    /** Atomically clears the gate and records the applicable outcome. */
    fun finishQuietAttempt(refused: Long? = null, updated: Long? = null) {}
    var quietUpdatedCode: Long
        get() = 0
        set(@Suppress("UNUSED_PARAMETER") value) {}
}

data class QuietAttempt(val versionCode: Long, val sessionId: Int, val startedAtMs: Long, val source: String)

enum class QuietJobResult { FINISHED, DEFERRED }

/** The two things the package manager knows. */
interface ApkInspector {
    /** Null when the file cannot be read as an APK. Never throws. */
    fun inspect(file: File): ApkFacts?
    val installedPackage: String
    val installedVersionCode: Long

    /** Lower-case hex SHA-256 of the installed app's signing certificates; empty if unknown. */
    fun installedSigners(): Set<String>
}

/** Installs a verified file without a question (0.16). Returns false when that is not possible; on success the app is ended by Android. */
interface QuietInstaller {
    /** False when Android would certainly ask (the "install unknown apps" switch is off). */
    fun possible(): Boolean

    /** Recheck [mayCommit] on the main thread immediately before commit. Null means deferred, not refused. */
    suspend fun install(file: File, sha256: String, versionCode: Long, mayCommit: (sessionId: Int) -> Boolean): Boolean?

    /** False for a missing or uncommitted session; null when Android cannot be queried. */
    fun submitted(sessionId: Int): Boolean? = null
    fun abandon(sessionId: Int) {}
}

/** Hands a finished, verified file to the system installer (Android asks the user). */
fun interface ApkInstaller {
    fun install(file: File)
}

/**
 * Updates inside the app: asks `latest.json` of the home server, downloads, checks the whole chain ([UpdateVerifier]) and hands the
 * file to Android's installer. With [UpdatePrefs.autoInstall] (0.16) a found version is loaded quietly on an unmetered network and
 * installed by [installQuietly] once the app is out of use; otherwise both happen on request only.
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
    /** 0.16: the way without a question; null = there is none. */
    private val quiet: QuietInstaller? = null,
    private val quietNetwork: () -> QuietDownloadNetwork? = { null },
    /** A quietly loaded file is ready: the host plans [installQuietly] for when the app is out of use. */
    private val onQuietReady: () -> Unit = {},
    private val sourceVersion: () -> String = { "0" },
    private val manualAllowed: () -> Boolean = { true },
    /** A silent update must not disable wake if the user cannot be told how to restore it. */
    private val wakeNoticeSafe: () -> Boolean = { true },
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private fun sourceKey(own: HttpUrl? = base()) = "${sourceVersion()}|${own.orEmptyUrl()}|${github?.latestUrl().orEmptyUrl()}"
    private fun HttpUrl?.orEmptyUrl() = this?.toString().orEmpty()
    private var selectedSource = sourceKey()
    private fun approved(info: UpdateInfo) = info.source == sourceKey()
    private val _lastCheck = MutableStateFlow(prefs.lastCheckAtMs.takeIf { it > 0 && prefs.lastSource == selectedSource })
    /** When the server last answered with a usable file (epoch ms); null = never. */
    val lastCheckAtMs: StateFlow<Long?> = _lastCheck.asStateFlow()

    private val _refusedCode = MutableStateFlow(prefs.autoRefusedCode)
    /** Changes when a version stops (or starts again) being handled without the user, see [handledQuietly]. */
    val refusedCode: StateFlow<Long> = _refusedCode.asStateFlow()

    @Volatile private var job: Job? = null
    private var cleanupJob: Job? = null
    private var attemptExpiry: Job? = null
    private var checkingState: UpdateState? = null
    private data class ManualRequest(val info: UpdateInfo, val install: Boolean)
    private var queued: ManualRequest? = null
    private var quietStaging = false
    private var askedSinceStart = false

    init {
        // Pre-binding caches are deliberately not restored. A broken GitHub binding must never become an own-server update.
        val stored = prefs.lastJson?.takeIf { prefs.lastSource == selectedSource }?.let(UpdateParser::parse)?.let { info ->
            val asset = prefs.lastApkUrl
            when {
                asset == null && base() != null -> info.copy(source = selectedSource)
                asset != null && github?.validApkUrl(asset, info.apk) != null ->
                    info.copy(origin = UpdateOrigin.GITHUB, apkUrl = asset, source = selectedSource)
                else -> null
            }
        }
        UpdateDecision.of(inspector.installedVersionCode, stored).let { c ->
            if (c is UpdateCheck.Available) {
                // A file that was loaded before the process ended is still there; it is verified again right before the install.
                val file = File(dir, "update-${c.info.versionCode}.apk")
                _state.value = if (prefs.pendingCode == c.info.versionCode && file.isFile && file.length() == c.info.size) {
                    UpdateState.Ready(c.info, file)
                } else UpdateState.Available(c.info)
            }
        }
        reconcileQuietAttempt()
        watchAttemptExpiry()
    }

    /** Called after the durable selection changes (including removing the selected server). */
    fun sourceChanged() {
        val next = sourceKey()
        if (next == selectedSource) return
        selectedSource = next
        askedSinceStart = false
        queued = null
        checkingState = null
        _state.value = UpdateState.Idle
        prefs.saveAnnouncement(null, null, null, 0, 0)
        _lastCheck.value = null
        val previous = job
        previous?.cancel()
        reconcileQuietAttempt()
        if (visible()) scope.launch {
            previous?.join()
            if (selectedSource == next && visible() && !askedSinceStart) checkOnOpen()
        }
    }

    /** Called when the app opens: at every start, afterwards at most every [minIntervalMs]; quiet on failure. */
    fun checkOnOpen() {
        reconcileQuietAttempt()
        val last = _lastCheck.value ?: 0L
        if (askedSinceStart && last > 0 && clock() - last in 0 until minIntervalMs) {
            continueAutomatically() // found earlier on mobile data, now on Wi-Fi
            return
        }
        askedSinceStart = true
        check(manual = false)
    }

    /** True when [info] is taken care of without the user: no dialog then. */
    fun handledQuietly(info: UpdateInfo): Boolean = autoEligible(info) && wakeNoticeSafe()

    private fun autoEligible(info: UpdateInfo) = approved(info) && prefs.autoInstall &&
        info.versionCode > inspector.installedVersionCode && prefs.autoRefusedCode != info.versionCode && quiet?.possible() == true

    private fun continueAutomatically() {
        if (quietlyReady()) onQuietReady() else loadQuietly()
    }

    private fun loadQuietly() {
        val info = (_state.value as? UpdateState.Available)?.info ?: return
        if (busy() || prefs.quietAttempt != null || !handledQuietly(info)) return
        val network = quietNetwork()?.takeIf { it.eligible() } ?: return
        load(info, installAfter = false, network = network)
    }

    /** Opt-out cancels only automatic work. An opt-in may retry a previously refused version. */
    fun autoInstallChanged() {
        if (!prefs.autoInstall) {
            if (when (val s = _state.value) {
                    is UpdateState.Downloading -> s.quiet
                    is UpdateState.Verifying -> s.quiet
                    else -> false
                }) job?.cancel()
            reconcileQuietAttempt()
            return
        }
        refuse(0)
        continueAutomatically()
    }

    /** A checked file waits and may be installed without a question. */
    private fun ready() = (_state.value as? UpdateState.Ready)
        ?: (checkingState as? UpdateState.Ready)?.takeIf { _state.value == UpdateState.Checking }
    fun quietlyReady(): Boolean = prefs.quietAttempt == null && ready()?.let { autoEligible(it.info) } == true

    /**
     * Installs the waiting file without a question. The caller makes sure that the app is out of use: on success Android ends it.
     * Temporary interference defers; a definitive refusal leaves the verified APK for manual installation.
     */
    suspend fun installQuietly(inUse: () -> Boolean = visible): QuietJobResult {
        reconcileQuietAttempt()
        val s = ready() ?: return QuietJobResult.FINISHED
        val platform = quiet ?: return QuietJobResult.FINISHED
        val code = s.info.versionCode
        fun blocked(): QuietJobResult? = when {
            ready() != s || !autoEligible(s.info) || prefs.quietAttempt != null -> QuietJobResult.FINISHED
            busy() || queued != null || inUse() -> QuietJobResult.DEFERRED
            !wakeNoticeSafe() -> QuietJobResult.FINISHED.also { refuse(code) }
            else -> null
        }
        blocked()?.let { return it }
        if (quietStaging) return QuietJobResult.DEFERRED
        quietStaging = true
        try {
            val verdict = verifyReady(s)
            blocked()?.let { return it }
            if (verdict is Verdict.Rejected) {
                refuse(code)
                prefs.pendingCode = 0
                cleanupJob = scope.launch(io) { s.file.delete() }
                _state.value = UpdateState.Failed(verdict.message, s.info)
                cleanupJob?.join()
                return QuietJobResult.FINISHED
            }
            var decision: QuietJobResult? = null
            var attempt: QuietAttempt? = null
            val submitted = try {
                platform.install(s.file, s.info.sha256, code) { session ->
                    decision = blocked()
                    if (decision != null) false else {
                        val record = QuietAttempt(code, session, clock(), requireNotNull(s.info.source))
                        attempt = record
                        if (prefs.recordQuietAttempt(record)) {
                            watchAttemptExpiry()
                            true
                        } else false
                    }
                }
            } catch (e: CancellationException) {
                // Cancellation after commit leaves the record for the result or reconciliation.
                throw e
            } catch (e: Exception) { false }
            if (submitted == true) return QuietJobResult.FINISHED
            attempt?.let { failedAttempt(it) }
            decision?.let { return it }
            if (submitted == null && attempt == null) return blocked() ?: QuietJobResult.DEFERRED
            if (attempt == null) blocked()?.let { return it }
            if (ready() == s && approved(s.info)) refuse(code)
            return QuietJobResult.FINISHED
        } finally {
            quietStaging = false
        }
    }

    /** Status belongs to both the persisted version and the platform session. Never abandon a different session. */
    fun quietStatus(code: Long, session: Int, success: Boolean) {
        val attempt = prefs.quietAttempt?.takeIf { it.versionCode == code && it.sessionId == session } ?: return
        if (success || inspector.installedVersionCode >= code) reconcileQuietAttempt(checkSession = false)
        else failedAttempt(attempt)
    }

    private fun failedAttempt(attempt: QuietAttempt) {
        if (prefs.quietAttempt != attempt) return
        quiet?.abandon(attempt.sessionId)
        finishAttempt(refused = attempt.versionCode)
    }

    private fun finishAttempt(refused: Long? = null, updated: Long? = null) {
        prefs.finishQuietAttempt(refused, updated)
        _refusedCode.value = prefs.autoRefusedCode
        attemptExpiry?.cancel()
        attemptExpiry = null
    }

    private fun reconcileQuietAttempt(checkSession: Boolean = true) {
        val installed = inspector.installedVersionCode
        val attempt = prefs.quietAttempt
        val code = attempt?.versionCode ?: prefs.legacyQuietCode.takeIf { it != 0L } ?: return
        when {
            installed >= code -> finishAttempt(updated = code.takeIf { installed == it })
            attempt == null -> finishAttempt(refused = code) // no trustworthy session id in the old marker
            attempt.source != sourceKey() || !prefs.autoInstall || clock() - attempt.startedAtMs !in 0 until ATTEMPT_TIMEOUT_MS ->
                failedAttempt(attempt)
            checkSession && quiet?.submitted(attempt.sessionId) == false -> failedAttempt(attempt)
        }
    }

    private fun watchAttemptExpiry() {
        attemptExpiry?.cancel()
        val attempt = prefs.quietAttempt ?: return
        attemptExpiry = scope.launch {
            delay((ATTEMPT_TIMEOUT_MS - (clock() - attempt.startedAtMs)).coerceIn(0, ATTEMPT_TIMEOUT_MS))
            if (prefs.quietAttempt == attempt) failedAttempt(attempt)
        }
    }

    private fun refuse(code: Long) {
        if (prefs.autoRefusedCode == code) return
        prefs.autoRefusedCode = code
        _refusedCode.value = code
    }

    /** Once after a quiet update: the version that is running now, otherwise false. */
    fun takeQuietlyUpdated(): Boolean {
        val code = prefs.quietUpdatedCode
        if (code == 0L || inspector.installedVersionCode < code) return false
        prefs.quietUpdatedCode = 0
        return inspector.installedVersionCode == code
    }

    /** The button in the settings: always asks, and says what happened. */
    fun checkNow() = check(manual = true)

    private fun check(manual: Boolean) {
        if (busy()) return
        val own = base()
        val source = sourceKey(own)
        val url = own?.let(DistEndpoint::latest)
        if (url == null && github == null) {
            if (manual) _state.value = UpdateState.Failed(Lang.s(R.string.sys_update_bad_address))
            return
        }
        val before = _state.value
        checkingState = before
        if (manual) _state.value = UpdateState.Checking
        var usable = false
        operate(after = { if (usable && source == sourceKey()) continueAutomatically() }) {
            try {
                val found = find(url)
                if (source != sourceKey()) return@operate
                val info = found.info?.copy(source = source)
                when (val c = UpdateDecision.of(inspector.installedVersionCode, info)) {
                    is UpdateCheck.Available -> {
                        // The same version is already downloaded and checked: stay at "Ready", do not fetch 57 MB again.
                        val kept = (before as? UpdateState.Ready)?.takeIf { it.info == c.info && stillValid(it) }
                        if (source != sourceKey()) return@operate
                        stamp(source, found.text, c.info, kept)
                        _state.value = kept ?: UpdateState.Available(c.info)
                        usable = true
                    }
                    UpdateCheck.UpToDate -> {
                        stamp(source, found.text, info, null)
                        _state.value = UpdateState.UpToDate
                    }
                    UpdateCheck.Unusable ->
                        checkFailed(manual, before, Lang.s(R.string.sys_update_no_version))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DistException) {
                if (source == sourceKey()) checkFailed(manual, before, e.message ?: Lang.s(R.string.sys_update_check_failed))
            } catch (e: Exception) {
                if (source == sourceKey()) checkFailed(manual, before, Lang.s(R.string.sys_update_check_failed))
            }
        }
    }

    private fun checkFailed(manual: Boolean, before: UpdateState, message: String) {
        // A queued Install still owns the verified offer while a refresh merely failed to answer.
        _state.value = if (manual && before !is UpdateState.Ready) UpdateState.Failed(message, before.offer()) else before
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

    private fun stamp(source: String, json: String, info: UpdateInfo?, kept: UpdateState.Ready?) {
        val now = clock()
        prefs.saveAnnouncement(source, json, info?.apkUrl, now, kept?.info?.versionCode ?: 0L)
        _lastCheck.value = now
    }

    private fun busy() = job != null

    /** Serializes checks, file work and manual handoff (production callers and scope are on Main). */
    private fun operate(after: () -> Unit = {}, block: suspend CoroutineScope.() -> Unit) {
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try { block() } finally {
                checkingState = null
                job = null
                val request = queued.also { queued = null }
                if (request == null || !startManual(request)) after()
            }
        }
        job = task
        task.start()
    }

    private fun UpdateState.offer(): UpdateInfo? = when (this) {
        is UpdateState.Available -> info
        is UpdateState.Ready -> info
        is UpdateState.Failed -> info
        is UpdateState.Downloading -> info
        is UpdateState.Verifying -> info
        else -> null
    }

    private fun offer() = _state.value.offer() ?: checkingState?.offer()

    /** True only when the exact offer was accepted, including queuing it behind a check in progress. */
    fun downloadAndInstall(expected: UpdateInfo? = offer()): Boolean = requestManual(expected, install = true)
    fun download(installAfter: Boolean = false) { requestManual(offer(), installAfter) }
    fun install() { downloadAndInstall() }

    private fun requestManual(expected: UpdateInfo?, install: Boolean): Boolean {
        val info = expected?.takeIf { it == offer() && approved(it) } ?: return false
        if (!manualAllowed() || prefs.quietAttempt != null) return false
        val request = ManualRequest(info, install)
        if (!busy()) return startManual(request)
        val s = _state.value
        if (checkingState == null && (s as? UpdateState.Downloading)?.quiet != true && (s as? UpdateState.Verifying)?.quiet != true) return false
        queued = request
        return true
    }

    private fun startManual(request: ManualRequest): Boolean {
        val info = request.info
        if (!manualAllowed() || prefs.quietAttempt != null || info != offer() || !approved(info)) return false
        if (request.install) refuse(info.versionCode) // the manual handoff wins a race with a staged quiet session
        val ready = _state.value as? UpdateState.Ready
        if (ready != null) {
            if (!request.install) return false
            operate { installReady(ready) }
        } else load(info, request.install, network = null)
        return true
    }

    private fun load(info: UpdateInfo, installAfter: Boolean, network: QuietDownloadNetwork?) {
        val quietly = network != null
        val fromGitHub = info.origin == UpdateOrigin.GITHUB
        val own = base()
        if (info.source != sourceKey(own)) return
        val url = if (fromGitHub) github?.validApkUrl(info.apkUrl, info.apk) else own?.let { DistEndpoint.apk(it, info.apk) }
        if (url == null) {
            if (!quietly) _state.value = UpdateState.Failed(Lang.s(R.string.sys_update_bad_address), info)
            return
        }
        // A file that did not arrive is no message when nobody asked for it: the next start tries again.
        fun failed(message: String) = if (quietly) UpdateState.Available(info) else UpdateState.Failed(message, info)
        _state.value = UpdateState.Downloading(info, 0, quietly)
        var downloaded = false
        operate(after = { if (downloaded && quietly && quietlyReady()) onQuietReady() }) {
            val part = File(dir, "update-${info.versionCode}.apk.part")
            val apk = File(dir, "update-${info.versionCode}.apk")
            suspend fun discard(result: UpdateState) = withContext(NonCancellable) {
                withContext(io) { part.delete(); apk.delete() }
                if (approved(info)) _state.value = result
            }
            try {
                prefs.pendingCode = 0
                cleanupJob?.join()
                withContext(io) {
                    dir.mkdirs()
                    clearDir()
                }
                val digest = MessageDigest.getInstance("SHA-256")
                val transfer = coroutineContext[Job]!!
                fun allowedTransfer() {
                    transfer.ensureActive()
                    if (network != null && (!prefs.autoInstall || !network.eligible())) throw CancellationException("automatic transfer no longer allowed")
                }
                val written = network?.watch { transfer.cancel() }.use {
                    allowedTransfer()
                    if (!approved(info)) throw CancellationException("update source changed")
                    val default = if (fromGitHub) githubHttp() else http()
                    val client = network?.bind(default) ?: default
                    client.open(url) { r ->
                        allowedTransfer()
                        val declared = r.body.contentLength()
                        if (declared >= 0 && declared != info.size) throw DistException(Lang.s(R.string.sys_update_reject_size))
                        var total = 0L
                        var lastReport = 0L
                        r.body.byteStream().use { input ->
                            part.outputStream().use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    allowedTransfer()
                                    val n = input.read(buf)
                                    allowedTransfer()
                                    if (n < 0) break
                                    total += n
                                    // More than announced: stop at once, nothing more is written to the phone.
                                    if (total > info.size) throw DistException(Lang.s(R.string.sys_update_too_big))
                                    digest.update(buf, 0, n)
                                    out.write(buf, 0, n)
                                    if (total - lastReport >= REPORT_EVERY) {
                                        lastReport = total
                                        _state.update { s -> if (s is UpdateState.Downloading && s.info == info) s.copy(bytes = total) else s }
                                    }
                                }
                            }
                        }
                        total
                    }
                }
                allowedTransfer()
                _state.value = UpdateState.Verifying(info, quietly)
                val sha = digest.digest().toHex()
                val verdict = withContext(io) {
                    if (!part.renameTo(apk)) throw IOException("rename")
                    verify(info, apk, written, sha)
                }
                if (!approved(info) || (quietly && !prefs.autoInstall)) throw CancellationException("update no longer allowed")
                when (verdict) {
                    Verdict.Ok -> {
                        prefs.pendingCode = info.versionCode
                        val ready = UpdateState.Ready(info, apk)
                        _state.value = ready
                        downloaded = true
                        if (installAfter && visible()) installReady(ready)
                    }
                    is Verdict.Rejected -> {
                        withContext(io) { apk.delete() }
                        // A file that does not pass is said, once: it is not fetched again and again behind the user's back.
                        if (quietly) refuse(info.versionCode)
                        _state.value = UpdateState.Failed(verdict.message, info)
                    }
                }
            } catch (e: CancellationException) {
                discard(UpdateState.Available(info))
                throw e
            } catch (e: Exception) {
                discard(if (isActive) {
                    failed((e as? DistException)?.message ?: Lang.s(R.string.sys_update_download_failed))
                } else UpdateState.Available(info))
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
    private suspend fun installReady(s: UpdateState.Ready) {
        val verdict = verifyReady(s)
        if (_state.value != s || !approved(s.info) || !manualAllowed()) return
        when (verdict) {
            Verdict.Ok -> try {
                installer.install(s.file)
            } catch (e: Exception) {
                _state.value = UpdateState.Failed(Lang.s(R.string.sys_update_install_failed), s.info)
            }
            is Verdict.Rejected -> {
                prefs.pendingCode = 0
                withContext(io) { s.file.delete() }
                if (approved(s.info)) _state.value = UpdateState.Failed(verdict.message, s.info)
            }
        }
    }

    private suspend fun verifyReady(s: UpdateState.Ready): Verdict = try {
        withContext(io) { verify(s.info, s.file, s.file.length(), hashOf(s.file)) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Verdict.Rejected(Reject.UNREADABLE, Lang.s(R.string.sys_update_file_gone))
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
        val retained = ready()?.takeIf { approved(it.info) }?.file
        if (retained == null) prefs.pendingCode = 0
        cleanupJob = scope.launch(io) {
            runCatching {
                dir.listFiles().orEmpty().filter { it != retained }.forEach { it.delete() }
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
        const val CHECK_INTERVAL_MS = 60L * 60 * 1000
        internal const val ATTEMPT_TIMEOUT_MS = 15L * 60 * 1000
        private const val MAX_JSON = 64L * 1024
        private const val MAX_API = 512L * 1024
        const val OWN_PROBE_MS = 6_000L
        private const val REPORT_EVERY = 256L * 1024
    }
}
