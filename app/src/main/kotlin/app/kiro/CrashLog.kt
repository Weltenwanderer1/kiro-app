package app.kiro

import app.kiro.i18n.Lang
import androidx.compose.ui.res.stringResource
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.SystemClock
import app.kiro.crash.CrashActivity
import app.kiro.crash.CrashReport
import app.kiro.ui.PrimaryButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.io.File

/**
 * Keeps the stack trace of the last crash (no chat content, no secrets: only class/method names and the message)
 * so the user can send it from the phone without adb. Shown once on the next start.
 */
object CrashLog {
    private fun file(context: Context) = CrashReport.file(context)

    /**
     * Writes the stack trace of an uncaught exception to `last-crash.txt`; a crash within [CrashReport.STARTUP_WINDOW_MS] of the
     * process start then opens the [CrashActivity] (own process, classic views), because the Compose dialog below never comes up
     * when the app dies before its first screen. Only after that the previous handler runs (it kills the process).
     */
    fun install(
        context: Context,
        uptimeMs: () -> Long = { SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() },
        openReport: (Context) -> Unit = { it.startActivity(CrashActivity.intent(it)) },
    ) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val target = file(app)
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                // The head line is worded in the chosen language; if that is not possible in a dying process, a plain English one.
                val seconds = (uptimeMs() / 1000.0).toString()
                val head = runCatching {
                    Lang.s(R.string.crash_file_header, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, Build.VERSION.RELEASE, Build.MANUFACTURER, Build.MODEL, thread.name, seconds)
                }.getOrElse {
                    "Kiro ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · Android ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL} · Thread ${thread.name} · $seconds s after process start"
                }
                target.writeText(head + "\n\n" + error.stackTraceToString().take(12_000))
            }
            runCatching { if (CrashReport.shouldOpenReport(uptimeMs())) openReport(app) }
            previous?.uncaughtException(thread, error)
        }
    }

    fun take(context: Context): String? {
        val f = file(context)
        if (!f.exists()) return null
        return runCatching { f.readText() }.getOrNull().also { f.delete() }
    }
}

@Composable
fun CrashReportDialog() {
    val context = LocalContext.current
    var report by remember { mutableStateOf(CrashLog.take(context)) }
    val r = report ?: return
    AlertDialog(
        onDismissRequest = { report = null },
        title = { Text(stringResource(R.string.crash_dialog_title)) },
        text = { Text(stringResource(R.string.crash_dialog_text)) },
        confirmButton = {
            PrimaryButton(onClick = {
                report = null
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Lang.s(R.string.crash_report_title) + "\n\n$r")
                context.startActivity(Intent.createChooser(send, Lang.s(R.string.crash_send_chooser)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text(stringResource(R.string.crash_send)) }
        },
        dismissButton = { TextButton(onClick = { report = null }) { Text(stringResource(R.string.crash_close)) } },
    )
}
