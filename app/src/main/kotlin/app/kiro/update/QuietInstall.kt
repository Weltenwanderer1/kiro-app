package app.kiro.update

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import app.kiro.KiroApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal fun retryQuietJob(result: QuietJobResult, eligible: Boolean, onScreen: Boolean): Boolean =
    result == QuietJobResult.DEFERRED && eligible && !onScreen

/**
 * Updates the app through its own installer session (0.16). Android 12+ lets an app update itself without a question when it holds
 * UPDATE_PACKAGES_WITHOUT_USER_ACTION, may install apps at all and the new file targets a recent Android. It still decides itself:
 * the answer comes to [QuietInstallReceiver].
 */
class AndroidQuietInstaller(private val context: Context) : QuietInstaller {
    override fun possible(): Boolean = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    override fun submitted(sessionId: Int): Boolean? = runCatching {
        val info = context.packageManager.packageInstaller.getSessionInfo(sessionId)
        info != null && info.appPackageName == context.packageName && info.isCommitted
    }.getOrNull()

    override fun abandon(sessionId: Int) {
        runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
    }

    override suspend fun install(file: File, sha256: String, versionCode: Long, mayCommit: (Int) -> Boolean): Boolean? = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        var submitted = false
        try {
            installer.openSession(id).use { session ->
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    session.openWrite("kiro.apk", 0, file.length()).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                        session.fsync(out)
                    }
                }
                // The very bytes that were handed over, not the file as it was a moment ago.
                if (!digest.digest().joinToString("") { "%02x".format(it) }.equals(sha256, ignoreCase = true)) throw IOException("hash")
                withContext(Dispatchers.Main.immediate) {
                    ensureActive()
                    val status = QuietInstallReceiver.sender(context, id, versionCode)
                    if (mayCommit(id)) {
                        session.commit(status)
                        submitted = true
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!submitted) throw e // closing a submitted session is not an install refusal
        } finally {
            if (!submitted) abandon(id)
        }
        if (submitted) true else null
    }
}

/** Platform results are accepted only for the matching journal entry. Not exported. */
class QuietInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION || !intent.hasExtra(PackageInstaller.EXTRA_STATUS)) return
        val id = intent.getIntExtra(SESSION, -1)
        if (id < 0 || id != intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val code = intent.getLongExtra(VERSION, -1)
        runCatching {
            (context.applicationContext as? KiroApplication)?.container?.updates?.quietStatus(code, id, status == PackageInstaller.STATUS_SUCCESS)
        }
    }

    companion object {
        private const val ACTION = "app.kiro.update.QUIET_INSTALL"
        private const val VERSION = "app.kiro.update.VERSION"
        private const val SESSION = "app.kiro.update.SESSION"

        /** Mutable because the system adds the status; explicit, so nobody else can be addressed. */
        internal fun sender(context: Context, session: Int, versionCode: Long) = PendingIntent.getBroadcast(
            context, session, Intent(ACTION).setClass(context, QuietInstallReceiver::class.java)
                .putExtra(VERSION, versionCode).putExtra(SESSION, session),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        ).intentSender
    }
}

/**
 * Runs a while after the app was left, also when its process was ended meanwhile. Short trips (camera, file picker, a sign-in in the
 * browser) come back before that and cancel it.
 */
class QuietInstallJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val container = (application as? KiroApplication)?.container ?: return false
        if (container.onScreen || !container.updates.quietlyReady()) return false // leaving the app plans it again
        work = scope.launch {
            var retry = false
            try {
                val outcome = container.updates.installQuietly(container::inUse)
                retry = retryQuietJob(outcome, container.updates.quietlyReady(), container.onScreen)
            } finally {
                if (isActive) jobFinished(params, retry)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        val container = (application as? KiroApplication)?.container ?: return false
        return retryQuietJob(QuietJobResult.DEFERRED, container.updates.quietlyReady(), container.onScreen)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ID = 1600
        const val DELAY_MS = 2L * 60 * 1000
        private const val LATEST_MS = 15L * 60 * 1000

        fun plan(context: Context) {
            runCatching {
                context.getSystemService(JobScheduler::class.java).schedule(
                    JobInfo.Builder(ID, ComponentName(context, QuietInstallJob::class.java))
                        .setMinimumLatency(DELAY_MS).setOverrideDeadline(LATEST_MS).build(),
                )
            }
        }

        fun cancel(context: Context) {
            runCatching { context.getSystemService(JobScheduler::class.java).cancel(ID) }
        }
    }
}
