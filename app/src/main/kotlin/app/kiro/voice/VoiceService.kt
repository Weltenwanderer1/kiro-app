package app.kiro.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.kiro.KiroApplication
import app.kiro.MainActivity
import app.kiro.R
import app.kiro.wake.WakeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** The buttons of the permanent notification. */
enum class ServiceAction(val code: String, val label: String) {
    END("end", "Beenden"),
    PAUSE("pause", "Pause"),
    RESUME("resume", "Weiter"),
    OFF("off", "Aus"),
}

/** What the permanent notification says and offers. Only fixed sentences: never anything that was said. */
data class VoiceNotice(val title: String, val actions: List<ServiceAction>)

object VoiceNoticeModel {
    const val TALKING = "Gespräch mit Kiro läuft"

    /** Null: nothing to keep alive, the service stops. */
    fun of(talking: Boolean, wake: WakeState): VoiceNotice? = when {
        talking -> VoiceNotice(TALKING, listOf(ServiceAction.END))
        wake == WakeState.LISTENING -> VoiceNotice("Kiro hört auf „Hey Kiro“", listOf(ServiceAction.PAUSE, ServiceAction.OFF))
        wake == WakeState.PAUSED -> VoiceNotice("„Hey Kiro“ ist pausiert", listOf(ServiceAction.RESUME, ServiceAction.OFF))
        wake == WakeState.WAITING_FOR_CHARGER -> VoiceNotice("„Hey Kiro“ wartet auf das Ladegerät", listOf(ServiceAction.OFF))
        wake == WakeState.UNAVAILABLE -> VoiceNotice("„Hey Kiro“ ist gerade nicht verfügbar", listOf(ServiceAction.OFF))
        else -> null
    }
}

object VoiceChannels {
    /** The permanent line of the foreground service. Quiet. */
    const val SERVICE = "voice_service"

    /** "Entsperren, um mit Kiro zu reden" and "Gespräch beendet": heard once through our own sound, so the channel itself is silent. */
    const val HINT = "voice_hint"

    fun create(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(SERVICE, "Sprache", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Dauer-Hinweis, solange Kiro zuhört („Hey Kiro“) oder ein Gespräch läuft."
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    setShowBadge(false)
                },
                NotificationChannel(HINT, "„Hey Kiro“-Hinweise", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "„Entsperren, um mit Kiro zu reden“ und wenn ein Gespräch im Hintergrund enden musste."
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    setSound(null, null)
                    setShowBadge(false)
                },
            ),
        )
    }
}

object VoiceNotifications {
    const val SERVICE_ID = 3
    const val UNLOCK_ID = 9200
    const val PROBLEM_ID = 9201
    const val PUBLIC_TALKING = VoiceNoticeModel.TALKING

    private val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun openApp(context: Context, code: Int, intent: Intent): PendingIntent = PendingIntent.getActivity(context, code, intent, flags)

    private fun publicVersion(context: Context, channel: String, title: String): Notification =
        NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_stat_kiro).setContentTitle(title).build()

    fun service(context: Context, notice: VoiceNotice): Notification {
        val b = NotificationCompat.Builder(context, VoiceChannels.SERVICE)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(notice.title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            // On the lock screen only the headline: no conversation content ever goes into this notification.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(context, VoiceChannels.SERVICE, notice.title))
            .setContentIntent(openApp(context, 30, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)))
        notice.actions.forEachIndexed { i, a ->
            val intent = Intent(context, VoiceService::class.java).putExtra(VoiceService.EXTRA_ACTION, a.code)
            b.addAction(NotificationCompat.Action.Builder(0, a.label, PendingIntent.getService(context, 40 + i + a.ordinal * 4, intent, flags)).build())
        }
        return b.build()
    }

    /** "Entsperren, um mit Kiro zu reden": visible on the lock screen on purpose (it is the whole point), tapping opens the talk mode after the unlock. */
    fun unlockHint(context: Context): Notification =
        NotificationCompat.Builder(context, VoiceChannels.HINT)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(UNLOCK_TEXT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setTimeoutAfter(2 * 60_000L)
            .setSilent(true)
            .setContentIntent(openApp(context, 31, TalkIntent.create(context)))
            .build()

    const val UNLOCK_TEXT = "Entsperren, um mit Kiro zu reden"
    const val PROBLEM_TITLE = "Gespräch mit Kiro beendet"

    fun problem(context: Context, text: String): Notification =
        NotificationCompat.Builder(context, VoiceChannels.HINT)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(PROBLEM_TITLE)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(context, VoiceChannels.HINT, PROBLEM_TITLE))
            .setAutoCancel(true)
            .setTimeoutAfter(10 * 60_000L)
            .setSilent(true)
            .setContentIntent(openApp(context, 32, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)))
            .build()
}

/**
 * The foreground service of type **microphone**. It exists for one reason: Android lets an app keep recording after the
 * screen went off only while such a service runs, and only if it was started while the app was visible. It runs while
 * a conversation is going on or "Hey Kiro" is switched on, shows the permanent notification (with Beenden / Pause / Aus)
 * and holds the partial wake lock that keeps the CPU awake for the microphone. The listening itself is done by
 * [app.kiro.wake.WakeController] and [ConversationHost]; this class only anchors them in the system.
 *
 * Not sticky: a restart by Android would be a start from the background, which the microphone type forbids.
 */
class VoiceService : Service() {
    private var scope: CoroutineScope? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var power: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runCatching { VoiceChannels.create(this) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val container = (application as? KiroApplication)?.container
        // A button of the notification first: "Beenden" must work even if everything else is already gone.
        when (intent?.getStringExtra(EXTRA_ACTION)) {
            ServiceAction.END.code -> runCatching { container?.talk?.end(EndReason.USER) }
            ServiceAction.PAUSE.code -> runCatching { container?.wake?.pause() }
            ServiceAction.RESUME.code -> runCatching { container?.wake?.resume() }
            ServiceAction.OFF.code -> runCatching { container?.wake?.turnOff() }
        }
        val notice = container?.let { VoiceNoticeModel.of(it.talk.active, it.wake.state.value) }
        if (container == null || notice == null) {
            // Nothing to keep alive. A service started for the foreground must still enter it once before it may stop.
            runCatching { enterForeground(VoiceNotifications.service(this, VoiceNotice("Kiro", emptyList()))) }
            leave()
            return START_NOT_STICKY
        }
        try {
            enterForeground(VoiceNotifications.service(this, notice))
        } catch (e: Exception) {
            // Android refused (started from the background, microphone permission missing, ...): the next visible start tries again.
            // Only a fresh start ends here. A service that already runs in the foreground keeps running: a failing
            // refresh of its notification must not kill a conversation or the listener.
            if (scope == null) {
                foregroundOk = false
                stopSelf()
            }
            return START_NOT_STICKY
        }
        foregroundOk = true
        if (scope == null) {
            val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            scope = s
            watchState(s, container)
            registerPower(container)
        }
        container.wake.refresh()
        return START_NOT_STICKY
    }

    private fun watchState(s: CoroutineScope, container: app.kiro.AppContainer) {
        s.launch {
            combine(container.talk.state, container.wake.state) { t, w -> t.active to w }.collect { (talking, wake) ->
                val notice = VoiceNoticeModel.of(talking, wake)
                if (notice == null) {
                    leave()
                } else {
                    runCatching { getSystemService(NotificationManager::class.java).notify(VoiceNotifications.SERVICE_ID, VoiceNotifications.service(this@VoiceService, notice)) }
                    holdWakeLock(talking || wake == WakeState.LISTENING, s)
                }
            }
        }
    }

    private fun registerPower(container: app.kiro.AppContainer) {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                runCatching { container.wake.refresh() }
            }
        }
        power = r
        runCatching {
            ContextCompat.registerReceiver(
                this, r,
                IntentFilter().apply { addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED) },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    private var renew: Job? = null

    /** The CPU stays awake only while the microphone is really in use (a conversation or the keyword listener). */
    @SuppressLint("WakelockTimeout")
    private fun holdWakeLock(wanted: Boolean, s: CoroutineScope) {
        try {
            if (wanted) {
                if (renew == null) {
                    val wl = wakeLock ?: newVoiceWakeLock(getSystemService(PowerManager::class.java)).also { wakeLock = it }
                    wl.acquire(WAKELOCK_MS)
                    // A lock with a timeout, renewed while it is needed: never a lock that could outlive a crash.
                    renew = s.launch { while (true) { delay(WAKELOCK_MS / 2); wl.acquire(WAKELOCK_MS) } }
                }
            } else {
                renew?.cancel(); renew = null
                wakeLock?.let { if (it.isHeld) it.release() }
            }
        } catch (e: Exception) {
            // Without the lock the CPU may sleep; the conversation still works while the screen is on.
        }
    }

    private fun enterForeground(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        ServiceCompat.startForeground(this, VoiceNotifications.SERVICE_ID, n, type)
    }

    private fun leave() {
        foregroundOk = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        foregroundOk = false
        runCatching { power?.let { unregisterReceiver(it) } }
        power = null
        renew?.cancel(); renew = null
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        scope?.cancel(); scope = null
        // The service is the anchor of the microphone: if it goes away, the listener must not keep recording.
        runCatching { (application as? KiroApplication)?.container?.wake?.refresh() }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ACTION = "app.kiro.voice.ACTION"
        private const val WAKELOCK_MS = 30 * 60_000L

        @Volatile var foregroundOk = false
            private set

        /** Starts the service; only works while the app is visible. False: Android refused (no crash). */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, VoiceService::class.java))
            true
        } catch (e: Exception) {
            false
        }
    }
}

/** [ServiceLink] for the real service. */
class AndroidServiceLink(private val context: Context) : ServiceLink {
    override fun ensureRunning() {
        val micOk = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micOk) VoiceService.start(context)
    }

    override val foreground: Boolean get() = VoiceService.foregroundOk
}

/** Small tones for "heard you", "over" and "did not work". Best effort: a tone that cannot play is not worth anything else. */
class AndroidChime : Chime {
    private val handler = Handler(Looper.getMainLooper())

    private fun tone(type: Int, ms: Int) {
        try {
            val g = ToneGenerator(AudioManager.STREAM_MUSIC, 60)
            g.startTone(type, ms)
            handler.postDelayed({ runCatching { g.release() } }, ms + 250L)
        } catch (e: Throwable) {
            // no tone
        }
    }

    override fun ack() = tone(ToneGenerator.TONE_PROP_ACK, 160)
    override fun ending() = tone(ToneGenerator.TONE_PROP_PROMPT, 140)
    override fun problem() = tone(ToneGenerator.TONE_PROP_NACK, 300)
}

/**
 * A call (or another voice call) takes over the audio: the conversation ends. Done through the audio MODE of the system
 * (ringing, in call, in communication) and not through an own audio-focus request: an own request would be knocked down by
 * Kiro's own reading aloud, which asks for focus too.
 */
class AudioModeWatch(private val context: Context) : FocusWatch {
    private fun busy(mode: Int) =
        mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_CALL_SCREENING

    override fun open(onLost: () -> Unit): AutoCloseable? = try {
        val am = context.getSystemService(AudioManager::class.java)
        val listener = AudioManager.OnModeChangedListener { mode -> if (busy(mode)) runCatching(onLost) }
        am.addOnModeChangedListener(ContextCompat.getMainExecutor(context), listener)
        AutoCloseable { runCatching { am.removeOnModeChangedListener(listener) } }
    } catch (e: Throwable) {
        null
    }
}

/** The two notices for the case that nobody looks at the screen. */
class AndroidHeyKiroNotifier(private val context: Context) : HeyKiroNotifier {
    private val manager = NotificationManagerCompat.from(context)

    private fun allowed(): Boolean =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun post(id: Int, n: Notification) {
        if (!allowed()) return
        try { manager.notify(id, n) } catch (e: Exception) { /* a notice that cannot be shown is not worth a crash */ }
    }

    override fun problem(text: String) = post(VoiceNotifications.PROBLEM_ID, VoiceNotifications.problem(context, text))
    override fun unlockHint() = post(VoiceNotifications.UNLOCK_ID, VoiceNotifications.unlockHint(context))
}

/** What the phone says about itself. */
object DeviceState {
    /** The lock screen is up (or the phone needs its PIN): the situation of a child that finds the phone on the table. */
    fun locked(context: Context): Boolean = try {
        val km = context.getSystemService(KeyguardManager::class.java)
        km.isKeyguardLocked || km.isDeviceLocked
    } catch (e: Throwable) {
        true // when in doubt, locked
    }

    fun charging(context: Context): Boolean = try {
        context.getSystemService(BatteryManager::class.java).isCharging
    } catch (e: Throwable) {
        false
    }
}

/**
 * The wake lock of the microphone service. NOT reference counted: [VoiceService.holdWakeLock] renews it with acquire() every
 * 15 minutes and releases it once; a counted lock would need one release per acquire and stay held (battery) after the
 * conversation is over.
 */
internal fun newVoiceWakeLock(pm: PowerManager): PowerManager.WakeLock =
    pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kiro:voice").apply { setReferenceCounted(false) }
