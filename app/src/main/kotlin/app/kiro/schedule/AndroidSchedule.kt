package app.kiro.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.kiro.KiroApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * "Senden planen" on the phone (0.9.4). One alarm, always for the soonest message: [AlarmManager.setExactAndAllowWhileIdle] when the
 * user allowed exact alarms (Android 12+: "Wecker & Erinnerungen"), otherwise [AlarmManager.setAndAllowWhileIdle], which Android may
 * move by a few minutes but which also runs in Doze. Behind the alarm sits a WorkManager job for the same moment (the safety net: it
 * runs even when the alarm was lost, e.g. after the permission was taken away), and the delivery itself is WorkManager work that runs
 * as soon as there is a network, so a message due while the phone had none still goes out - with the app closed.
 */
class AndroidScheduleBackend(private val context: Context) : ScheduleBackend {
    private val alarms get() = context.getSystemService(AlarmManager::class.java)

    override fun canScheduleExact(): Boolean = runCatching { alarms.canScheduleExactAlarms() }.getOrDefault(false)

    override fun arm(atMs: Long?) {
        val pending = alarmIntent(context)
        if (atMs == null) {
            runCatching { alarms.cancel(pending) }
            runCatching { WorkManager.getInstance(context).cancelUniqueWork(SWEEP) }
            return
        }
        try {
            if (canScheduleExact()) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
            else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
        } catch (e: SecurityException) {
            // The permission was taken away between the check and the call: the inexact alarm needs none.
            runCatching { alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending) }
        } catch (e: Exception) {
            // The safety net below still runs.
        }
        runCatching {
            val delay = (atMs - System.currentTimeMillis() + SAFETY_NET_MS).coerceAtLeast(SAFETY_NET_MS)
            WorkManager.getInstance(context).enqueueUniqueWork(SWEEP, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<SweepWorker>().setInitialDelay(delay, TimeUnit.MILLISECONDS).build())
        }
    }

    override fun requestDelivery() {
        runCatching {
            val request = OneTimeWorkRequestBuilder<DeliveryWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(DELIVER, ExistingWorkPolicy.REPLACE, request)
        }
    }

    companion object {
        const val ACTION_FIRE = "app.kiro.schedule.FIRE"
        private const val SWEEP = "kiro-scheduled-sweep"
        private const val DELIVER = "kiro-scheduled-deliver"
        private const val REQUEST_CODE = 9400

        /** The safety net runs a little after the alarm, so the alarm does the work when it works. */
        private const val SAFETY_NET_MS = 20_000L

        /** The alarm's PendingIntent: explicit, immutable, the same one every time (setting it again replaces the old alarm). */
        fun alarmIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context, REQUEST_CODE,
                Intent(context, ScheduledReceiver::class.java).setAction(ACTION_FIRE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        /** The system screen where the user allows exact alarms for this app (Android 12+). */
        fun exactAlarmSettingsIntent(context: Context): Intent =
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/**
 * Wakes the app for the scheduled messages: the alarm itself, a reboot or an update (alarms do not survive either), a changed clock, and
 * the user's decision about exact alarms. Always does the same: move what is due, point the alarm at the next one, deliver. Not
 * exported: only the system sends these. Nothing here ever throws into the system.
 */
class ScheduledReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        var handedOver = false
        try {
            val container = (context.applicationContext as? KiroApplication)?.container ?: return
            handedOver = true
            container.scope.launch {
                try {
                    container.scheduleTick(waitMs = RECEIVER_WAIT_MS)
                } catch (e: Exception) {
                    // The safety net and the next app start try again.
                } finally {
                    pending?.finish()
                }
            }
        } catch (e: Exception) {
            // A receiver must never crash the app.
        } finally {
            if (!handedOver) pending?.finish()
        }
    }

    private companion object {
        /** A broadcast may run about ten seconds; what does not get through in time is the delivery worker's job. */
        const val RECEIVER_WAIT_MS = 6_000L
    }
}

/** The safety net: the moment of the next message has come (or passed) and the alarm did not do it. */
class SweepWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as? KiroApplication)?.container ?: return Result.failure()
        withContext(Dispatchers.Main) { container.scheduleTick(waitMs = 20_000L) }
        return Result.success()
    }
}

/** Delivery of what is due: waits for the connection, hands the queue to the gateway, tries again later when it did not get through. */
class DeliveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as? KiroApplication)?.container ?: return Result.failure()
        val finished = withContext(Dispatchers.Main) { container.deliverScheduled(waitMs = 90_000L) }
        return if (finished) Result.success() else Result.retry()
    }
}
