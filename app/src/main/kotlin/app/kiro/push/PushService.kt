package app.kiro.push

import app.kiro.i18n.Lang
import app.kiro.R
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.kiro.KiroApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The foreground service that keeps the ntfy stream (and, through the process it keeps alive, the gateway
 * connection of a running turn) open while the app is in the background.
 *
 * Foreground-service type: **remoteMessaging**. It is the type Android names for "messages pushed to this device
 * from elsewhere", it has no daily limit (unlike `dataSync`, 6 h per 24 h since Android 15), and it is not on the
 * list of types that a boot receiver may no longer start (Android 15). The class does nothing but run
 * [PushController] and show the minimal "Kiro verbunden" notification.
 */
class PushService : Service() {
    private var scope: CoroutineScope? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runCatching { PushChannels.create(this) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val container = (application as? KiroApplication)?.container
        // Within seconds of startForegroundService() this must run, whatever else is true. A repeated start keeps the current text.
        try {
            enterForeground(NotificationFactory.status(this, container?.push?.status?.value?.let(PushStatusText::notification) ?: Lang.s(R.string.push_status_connecting)))
        } catch (e: Exception) {
            // Android refused (started from the background without exemption, missing permission, ...): wait for the next app start.
            stopSelf()
            return START_NOT_STICKY
        }
        if (container == null || !container.pushWanted) {
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }
        if (scope == null) {
            val s = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            scope = s
            s.launch {
                container.push.status.map { PushStatusText.notification(it) }.distinctUntilChanged().collect { text ->
                    runCatching {
                        getSystemService(NotificationManager::class.java).notify(NotificationFactory.STATUS_ID, NotificationFactory.status(this@PushService, text))
                    }
                }
            }
        }
        container.push.start()
        return START_STICKY
    }

    override fun onDestroy() {
        scope?.cancel()
        scope = null
        runCatching { (application as? KiroApplication)?.container?.push?.stop() }
        super.onDestroy()
    }

    private fun enterForeground(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        ServiceCompat.startForeground(this, NotificationFactory.STATUS_ID, n, type)
    }

    private fun stopForegroundAndSelf() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        /** Starts the service if it is not running. False if Android refused (no crash; the next app start tries again). */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, PushService::class.java))
            true
        } catch (e: Exception) {
            false
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, PushService::class.java)) }
        }
    }
}

/** After a reboot and after an app update: start the push service again, if push is switched on. */
class PushBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        try {
            val container = (context.applicationContext as? KiroApplication)?.container ?: return
            if (action == Intent.ACTION_MY_PACKAGE_REPLACED) runCatching { container.onUpdated() }
            if (container.pushWanted) PushService.start(context.applicationContext)
        } catch (e: Exception) {
            // Never let a receiver crash the app: the service starts with the next app start instead.
        }
    }
}
