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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Updates the app through its own installer session (0.16). Android 12+ lets an app update itself without a question when it holds
 * UPDATE_PACKAGES_WITHOUT_USER_ACTION, may install apps at all and the new file targets a recent Android. It still decides itself:
 * the answer comes to [QuietInstallReceiver].
 */
class AndroidQuietInstaller(private val context: Context) : QuietInstaller {
    override fun possible(): Boolean = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    override suspend fun install(file: File, sha256: String, versionCode: Long, mayCommit: () -> Boolean): Boolean? = withContext(Dispatchers.IO) {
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
                    if (mayCommit()) {
                        session.commit(QuietInstallReceiver.sender(context, id, versionCode))
                        submitted = true
                    }
                }
            }
            if (submitted) true else null
        } finally {
            if (!submitted) runCatching { installer.abandonSession(id) }
        }
    }
}

/** What became of the session. Success ends the process, so in practice only a refusal arrives here. Not exported. */
class QuietInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_SUCCESS) return
        // Android wants to ask: not from the background. The session goes, and the next start offers the version with the dialog.
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
            runCatching { context.packageManager.packageInstaller.abandonSession(id) }
        }
        val code = intent.getLongExtra(VERSION, -1)
        runCatching { (context.applicationContext as? KiroApplication)?.container?.updates?.quietRefused(code) }
    }

    companion object {
        private const val ACTION = "app.kiro.update.QUIET_INSTALL"
        private const val VERSION = "app.kiro.update.VERSION"

        /** Mutable because the system adds the status; explicit, so nobody else can be addressed. */
        internal fun sender(context: Context, session: Int, versionCode: Long) = PendingIntent.getBroadcast(
            context, session, Intent(ACTION).setClass(context, QuietInstallReceiver::class.java).putExtra(VERSION, versionCode),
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
        if (!container.updates.quietlyReady()) return false
        if (container.onScreen) return false // leaving the app plans it again
        work = scope.launch {
            // A running answer or conversation: Android tries again later.
            val later = container.inUse()
            try {
                if (!later) container.updates.installQuietly(container::inUse)
            } finally {
                if (work?.isCancelled != true) jobFinished(params, later)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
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
