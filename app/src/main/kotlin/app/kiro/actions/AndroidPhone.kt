package app.kiro.actions

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import app.kiro.KiroApplication

/**
 * [PhoneControl] on a real phone. Permissions: none dangerous. The torch goes through `CameraManager.setTorchMode`
 * (no CAMERA permission), media keys through `AudioManager`, "Nicht stören" through the notification policy access the
 * user grants in the system settings, apps through the launcher list (`queries` in the manifest).
 */
class AndroidPhone(private val context: Context) : PhoneControl {
    override fun startFirst(candidates: List<Intent>): Boolean {
        for (c in candidates) {
            try {
                context.startActivity(ActionIntents.forStart(c))
                return true
            } catch (e: Exception) {
                // No app for this one (ActivityNotFoundException), refused (SecurityException): the next candidate.
            }
        }
        return false
    }

    override fun setTorch(on: Boolean): Boolean = try {
        val cm = context.getSystemService(CameraManager::class.java)
        val withFlash = cm.cameraIdList.filter { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
        val id = withFlash.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
            ?: withFlash.firstOrNull()
        if (id == null) false else { cm.setTorchMode(id, on); true }
    } catch (e: Exception) {
        false
    }

    override fun mediaKey(cmd: MediaCmd): Boolean = try {
        val audio = context.getSystemService(AudioManager::class.java)
        val code = when (cmd) {
            MediaCmd.Play -> KeyEvent.KEYCODE_MEDIA_PLAY
            MediaCmd.Pause -> KeyEvent.KEYCODE_MEDIA_PAUSE
            MediaCmd.Next -> KeyEvent.KEYCODE_MEDIA_NEXT
            MediaCmd.Prev -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        true
    } catch (e: Exception) {
        false
    }

    override fun dndAccessGranted(): Boolean = try {
        context.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted
    } catch (e: Exception) {
        false
    }

    override fun setDnd(on: Boolean, minutes: Int?): Boolean = try {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
        val alarms = context.getSystemService(AlarmManager::class.java)
        val end = endIntent(context)
        if (on && minutes != null) {
            // Inexact on purpose (no exact-alarm permission): the end may come a few minutes late, never early.
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + minutes * 60_000L, end)
        } else {
            alarms.cancel(end)
        }
        true
    } catch (e: Exception) {
        false
    }

    @Suppress("QueryPermissionsNeeded")
    override fun launcherApps(): List<LauncherApp> = try {
        val pm = context.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(main, PackageManager.MATCH_ALL).mapNotNull { r ->
            val info = r.activityInfo ?: return@mapNotNull null
            if (info.packageName == context.packageName) return@mapNotNull null
            LauncherApp(r.loadLabel(pm).toString(), info.packageName, info.name)
        }
    } catch (e: Exception) {
        emptyList()
    }

    companion object {
        private const val END_REQUEST = 4711

        /** The broadcast that ends a timed "Nicht stören" (explicit, to our own receiver). */
        fun endIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, END_REQUEST,
            Intent(ActionReceiver.ACTION_DND_END).setComponent(ComponentName(context, ActionReceiver::class.java)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/**
 * Two jobs, both invisible: "Ablehnen" on an action notification, and the end of a timed "Nicht stören". Not exported;
 * nothing here ever throws into the system.
 */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            val container = (context.applicationContext as? KiroApplication)?.container ?: return
            when (intent?.action) {
                ACTION_DECLINE -> container.actions.decline(
                    intent.getStringExtra(EXTRA_INBOX_ID).orEmpty(),
                    intent.getStringExtra(EXTRA_RAW).orEmpty(),
                    server = intent.getStringExtra(EXTRA_SERVER),
                )
                ACTION_DND_END -> AndroidPhone(context.applicationContext).setDnd(false, null)
            }
        } catch (e: Exception) {
            // A receiver must never crash the app.
        }
    }

    companion object {
        const val ACTION_DECLINE = "app.kiro.action.DECLINE"
        const val ACTION_DND_END = "app.kiro.action.DND_END"
        const val EXTRA_INBOX_ID = "app.kiro.INBOX_ID"
        const val EXTRA_RAW = "app.kiro.ACTION_RAW"
        const val EXTRA_SERVER = "app.kiro.SERVER"
    }
}
