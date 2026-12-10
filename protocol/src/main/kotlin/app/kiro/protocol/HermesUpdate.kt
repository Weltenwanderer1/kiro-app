package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/*
 * `/update` (0.9.11): update Hermes on the server from the app. Hermes' own `/update` is a terminal command (the app hides
 * it, the gateway handler answers messaging platforms only), so the app uses the dashboard routes of the same listener,
 * behind the same cookie login (`hermes_cli/web_routers/actions.py`):
 *
 *   GET  api/hermes/update/check          what is installed / whether an update is there
 *   GET  api/hermes/update/active-work    what a restart would cut off
 *   POST api/hermes/update                starts `hermes update` (answers at once; the update runs on the server)
 *   GET  api/actions/hermes-update/status running / exit code of that process
 *   GET  api/hermes/update/receipt        the durable outcome (written by every run, survives the gateway restart)
 *
 * Nothing here touches the bell, the badge or a notification: the answers are local system lines in the chat.
 */

/** The server does not offer the update routes to this login (401, 403, 404). */
class HermesUpdateNotOffered : Exception("Dieser Server bietet kein Update über die App an.")

/** `GET api/hermes/update/check`. [behind]: 0 = current, -1 = count unknown, null = the check did not run. */
data class HermesUpdateCheck(
    val installMethod: String?,
    val currentVersion: String?,
    val behind: Long?,
    val updateAvailable: Boolean,
    val canApply: Boolean,
    val message: String?,
) {
    /** `1.0.0+394.gde69cdd.dirty` -> `1.0.0`; null when the server sent none. */
    val shownVersion: String? get() = currentVersion?.substringBefore('+')?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        fun parse(o: JsonObject) = HermesUpdateCheck(
            installMethod = o.str("install_method"),
            currentVersion = o.str("current_version"),
            behind = o.long("behind"),
            updateAvailable = o.bool("update_available") == true,
            canApply = o.bool("can_apply") == true,
            message = o.str("message")?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}

/** One unit of work a restart of Hermes would cut off (`active_work[]`). */
data class HermesActiveWork(val kind: String?, val title: String?, val profile: String?, val sessionId: String?) {
    /** What the confirmation shows for this unit. */
    val shown: String get() = title?.trim()?.takeIf { it.isNotEmpty() } ?: profile?.trim()?.takeIf { it.isNotEmpty() } ?: kind ?: "Arbeit"

    companion object {
        fun parseAll(o: JsonObject): List<HermesActiveWork> = o.arr("active_work").orEmpty().mapNotNull { e ->
            val u = e as? JsonObject ?: return@mapNotNull null
            HermesActiveWork(u.str("kind"), u.str("title"), u.str("profile"), u.str("session_id"))
        }
    }
}

/** `GET api/actions/hermes-update/status` (the `lines` tail is not used). */
data class HermesUpdateStatus(val running: Boolean, val exitCode: Long?, val waitingForIdle: Boolean) {
    companion object {
        fun parse(o: JsonObject) = HermesUpdateStatus(o.bool("running") == true, o.long("exit_code"), o.bool("waiting_for_idle") == true)
    }
}

/** `GET api/hermes/update/receipt`: [outcome] is `running` | `success` | `partial` | `failed` | `refused`. Times are epoch ms. */
data class HermesUpdateReceipt(
    val outcome: String?,
    val startedAtMs: Long?,
    val finishedAtMs: Long?,
    val preVersion: String?,
    val postVersion: String?,
    val actionId: String?,
) {
    /** The run is over (a receipt of a running update says `running` and has no end). */
    val isFinal: Boolean get() = !outcome.isNullOrBlank() && outcome != "running"

    companion object {
        fun parse(o: JsonObject): HermesUpdateReceipt? {
            val r = o.obj("receipt") ?: return null
            val summary = o.obj("summary")
            fun version(key: String) = r.obj(key)?.str("version")?.trim()?.takeIf { it.isNotEmpty() }
            return HermesUpdateReceipt(
                outcome = r.str("outcome") ?: summary?.str("outcome"),
                startedAtMs = isoMs(r.str("started_at")),
                finishedAtMs = isoMs(r.str("finished_at")),
                preVersion = version("pre_update"),
                postVersion = version("post_update") ?: summary?.str("post_version")?.trim()?.takeIf { it.isNotEmpty() },
                actionId = r.str("action_id") ?: summary?.str("action_id"),
            )
        }

        /** `2026-12-09T02:05:25.604861+00:00` -> epoch ms; null when it is none. */
        internal fun isoMs(s: String?): Long? = s?.let { runCatching { java.time.OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
    }
}

/** What `POST api/hermes/update` answered. */
sealed interface HermesUpdateStart {
    /** `ok:true`. [alreadyRunning]: the dashboard's own update process was alive already; nothing new was started. */
    data class Started(val actionId: String?, val alreadyRunning: Boolean) : HermesUpdateStart

    /**
     * `ok:false` with HTTP 200 (`_update_refused`): [error] is a code (`commit-build`, `dashboard_update_managed_externally`,
     * `docker_update_unsupported`, `apt_update_required`, `nix_update_unsupported`, `update_not_in_place`), [message] the
     * server's English text, [updateCommand] what to run by hand (may be empty).
     */
    data class Refused(val error: String?, val message: String?, val updateCommand: String?) : HermesUpdateStart

    companion object {
        fun parse(o: JsonObject): HermesUpdateStart =
            if (o.bool("ok") == true) Started(o.str("action_id"), o.bool("already_running") == true)
            else Refused(o.str("error"), o.str("message")?.trim(), o.str("update_command")?.trim())
    }
}

/** The five routes. Every call may throw [HermesUpdateNotOffered] or [ServerUnreachableException]. */
interface HermesUpdateBackend {
    suspend fun check(): HermesUpdateCheck
    suspend fun activeWork(): List<HermesActiveWork>
    suspend fun status(): HermesUpdateStatus

    /** The only call that changes anything on the server. */
    suspend fun start(): HermesUpdateStart

    /** Null when the server has no receipt yet (404). */
    suspend fun receipt(): HermesUpdateReceipt?
}

/** The dashboard routes over the signed-in [GatewayHttp] (cookie login, IO dispatcher, never the main thread). */
class HttpHermesUpdate(private val http: GatewayHttp) : HermesUpdateBackend {
    private fun body(r: RestReply): JsonObject {
        if (r.code == 401 || r.code == 403 || r.code == 404) throw HermesUpdateNotOffered()
        if (r.code !in 200..299) throw ServerUnreachableException("HTTP ${r.code}")
        return r.body ?: throw ServerUnreachableException("Antwort ist kein JSON-Objekt")
    }

    override suspend fun check() = HermesUpdateCheck.parse(body(http.restGet("api/hermes/update/check")))
    override suspend fun activeWork() = HermesActiveWork.parseAll(body(http.restGet("api/hermes/update/active-work")))
    override suspend fun status() = HermesUpdateStatus.parse(body(http.restGet("api/actions/hermes-update/status")))

    override suspend fun start(): HermesUpdateStart {
        val r = http.restPost("api/hermes/update", "{}")
        return HermesUpdateStart.parse(body(r))
    }

    override suspend fun receipt(): HermesUpdateReceipt? {
        val r = http.restGet("api/hermes/update/receipt")
        if (r.code == 404) return null
        return HermesUpdateReceipt.parse(body(r))
    }
}

/** Where the tracker puts its lines: a local system line of the chat the command was typed in (never stored, never pushed). */
fun interface HermesUpdateSink {
    fun line(title: String?, text: String, isError: Boolean)
}

/** What the UI shows of the flow. [Confirm] is the dialog. */
sealed interface HermesUpdateUi {
    data object Idle : HermesUpdateUi
    data object Checking : HermesUpdateUi
    data class Confirm(val version: String?, val workCount: Int, val workTitles: List<String>) : HermesUpdateUi
    data object Starting : HermesUpdateUi
    data object Watching : HermesUpdateUi
}

/**
 * `/update`: check -> active work -> confirmation -> start -> follow until the receipt says how it ended.
 *
 * The gateway restarts at the end of an update: requests that fail while following are expected and say nothing. A receipt
 * counts for this run when it carries the action id the start answered with, or began (or ended) no earlier than the start
 * (less [skewMs]: phone and server clocks differ by a little).
 */
class HermesUpdateTracker(
    private val scope: CoroutineScope,
    private val backend: HermesUpdateBackend,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pollMs: Long = 3_000,
    private val maxWatchMs: Long = 30 * 60_000L,
    private val skewMs: Long = 60_000,
) {
    private val _state = MutableStateFlow<HermesUpdateUi>(HermesUpdateUi.Idle)
    val state: StateFlow<HermesUpdateUi> = _state.asStateFlow()
    private var job: Job? = null
    private var decision: CompletableDeferred<Boolean>? = null

    /**
     * Runs `/update`. [ownSessionId]/[ownRunning]: the chat it was typed in; a chat that is not answering at the moment is not
     * "work that would be cut off". A second call while one runs only says so.
     */
    fun begin(sink: HermesUpdateSink, ownSessionId: String?, ownRunning: Boolean) {
        synchronized(this) {
            if (job?.isActive == true) {
                if (_state.value == HermesUpdateUi.Watching) sink.line(TITLE, "Es läuft gerade ein Update.", false)
                return
            }
            job = scope.launch {
                try {
                    run(sink, ownSessionId, ownRunning)
                } finally {
                    decision = null
                    _state.value = HermesUpdateUi.Idle
                }
            }
        }
    }

    /** The run in progress (tests wait for it). */
    internal val current: Job? get() = job

    /** "Aktualisieren" in the dialog. */
    fun confirm() { decision?.complete(true) }

    /** "Abbrechen" (or leaving the dialog): nothing is sent. */
    fun cancel() { decision?.complete(false) }

    fun close() { job?.cancel() }

    private suspend fun run(sink: HermesUpdateSink, ownSessionId: String?, ownRunning: Boolean) {
        _state.value = HermesUpdateUi.Checking
        // An update that runs already (started here or by the cron job's own dashboard action): follow it, ask nothing.
        val running = try { backend.status().running } catch (e: CancellationException) { throw e } catch (e: Exception) { false }
        if (running) {
            sink.line(TITLE, "Es läuft gerade ein Update.", false)
            watch(sink, clock(), null)
            return
        }
        val check = try {
            backend.check()
        } catch (e: CancellationException) {
            throw e
        } catch (e: HermesUpdateNotOffered) {
            sink.line(TITLE, e.message.orEmpty(), true)
            return
        } catch (e: Exception) {
            sink.line(TITLE, CHECK_FAILED, true)
            return
        }
        val version = check.shownVersion
        when {
            check.behind == null && !check.canApply -> return sink.line(TITLE, notPossible(check), true)
            check.behind == null -> return sink.line(TITLE, CHECK_FAILED, true)
            !check.updateAvailable -> return sink.line(TITLE, "Hermes ist aktuell" + (version?.let { " (Version $it)" } ?: "") + ".", false)
            !check.canApply -> return sink.line(TITLE, notPossible(check), true)
        }
        val work = try {
            backend.activeWork().filterNot { ownSessionId != null && !ownRunning && it.sessionId == ownSessionId }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HermesUpdateNotOffered) {
            emptyList()
        } catch (e: Exception) {
            emptyList() // the warning is a courtesy: no list, still ask
        }
        val answer = CompletableDeferred<Boolean>()
        decision = answer
        _state.value = HermesUpdateUi.Confirm(version, work.size, work.take(MAX_TITLES).map { it.shown })
        if (!answer.await()) return
        _state.value = HermesUpdateUi.Starting
        val startedAt = clock()
        val start = try {
            backend.start()
        } catch (e: CancellationException) {
            throw e
        } catch (e: HermesUpdateNotOffered) {
            sink.line(TITLE, e.message.orEmpty(), true)
            return
        } catch (e: Exception) {
            sink.line(TITLE, "Update konnte nicht gestartet werden.", true)
            return
        }
        when (start) {
            is HermesUpdateStart.Refused -> sink.line(TITLE, refusal(start), true)
            is HermesUpdateStart.Started -> {
                sink.line(TITLE, if (start.alreadyRunning) "Es läuft gerade ein Update." else "Update läuft … Hermes startet am Ende neu.", false)
                watch(sink, startedAt, start.actionId)
            }
        }
    }

    private suspend fun watch(sink: HermesUpdateSink, startedAt: Long, actionId: String?) {
        _state.value = HermesUpdateUi.Watching
        var dropped = false
        var endedWithoutReceipt = 0
        while (clock() - startedAt < maxWatchMs) {
            delay(pollMs)
            val status = try {
                backend.status()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                dropped = true // the gateway restarts at the end of an update: expected, not shown
                continue
            }
            if (status.running && !dropped) continue
            val receipt = try { backend.receipt() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            if (receipt != null && receipt.isFinal && countsForThisRun(receipt, startedAt, actionId)) {
                if (receipt.outcome == "success") sink.line(TITLE, "Hermes aktualisiert" + versions(receipt) + ".", false)
                else sink.line(TITLE, "Update fehlgeschlagen (${receipt.outcome}).", true)
                return
            }
            // The process is gone, no receipt of this run (e.g. `hermes update` refused at once: another update holds the lock, exit 2).
            val code = status.exitCode
            if (!status.running && code != null && code != 0L && ++endedWithoutReceipt >= 2) {
                sink.line(TITLE, if (code == LOCK_HELD_EXIT) "Es läuft schon ein Update." else "Update fehlgeschlagen (Exit $code).", true)
                return
            }
        }
        sink.line(TITLE, "Update-Status unbekannt – später mit /update prüfen.", false)
    }

    private fun countsForThisRun(r: HermesUpdateReceipt, startedAt: Long, actionId: String?): Boolean {
        if (actionId != null && r.actionId == actionId) return true
        val from = startedAt - skewMs
        return (r.startedAtMs ?: 0L) >= from || (r.finishedAtMs ?: 0L) >= from
    }

    private fun versions(r: HermesUpdateReceipt): String =
        if (r.preVersion != null && r.postVersion != null) ": v${r.preVersion} → v${r.postVersion}" else ""

    private fun notPossible(c: HermesUpdateCheck) = "Update über die App nicht möglich." + (c.message?.let { " " + it.replace(Regex("\\s+"), " ") } ?: "")

    private fun refusal(r: HermesUpdateStart.Refused): String {
        val why = when (r.error) {
            "commit-build" -> "Dieser Build bekommt keine Updates."
            "dashboard_update_managed_externally" -> "Updates laufen auf diesem Server außerhalb von Hermes."
            "docker_update_unsupported", "apt_update_required", "nix_update_unsupported" -> "Hermes ist hier als Paket oder Container installiert."
            else -> "Hermes lässt sich hier nicht an Ort und Stelle aktualisieren."
        }
        val cmd = r.updateCommand?.takeIf { it.isNotBlank() }?.let { " Auf dem Server: $it" }.orEmpty()
        return "Update abgelehnt. $why$cmd"
    }

    private companion object {
        const val TITLE = "/update"
        const val MAX_TITLES = 3
        const val CHECK_FAILED = "Update-Prüfung fehlgeschlagen."

        /** `UPDATE_EXIT_CONCURRENT`: another updater holds the install ("Another Hermes update is already running"). */
        const val LOCK_HELD_EXIT = 2L
    }
}
