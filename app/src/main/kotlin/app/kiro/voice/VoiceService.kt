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
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.kiro.KiroApplication
import app.kiro.MainActivity
import app.kiro.R
import app.kiro.i18n.Lang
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
enum class ServiceAction(val code: String, @StringRes private val labelRes: Int) {
    END("end", R.string.voice_action_end),
    PAUSE("pause", R.string.voice_action_pause),
    RESUME("resume", R.string.voice_action_resume),
    OFF("off", R.string.voice_action_off);

    /** In the language the app is shown in right now (read when the notification is built). */
    val label: String get() = Lang.s(labelRes)
}

/**
 * What the permanent notification says and offers. Only fixed sentences: never anything that was said.
 * [headsUp]: the line of a conversation that started while nobody looked at the app - it pops up once (0.9.9).
 */
data class VoiceNotice(val title: String, val actions: List<ServiceAction>, val headsUp: Boolean = false)

/** The fixed sentences of the live conversation's status line (0.9.9), one per phase. Never what was said or answered. */
object LiveStatusText {
    val STARTING: String get() = Lang.s(R.string.voice_status_starting)
    val LISTENING: String get() = Lang.s(R.string.voice_status_listening)
    val THINKING: String get() = Lang.s(R.string.voice_status_thinking)
    val SPEAKING: String get() = Lang.s(R.string.voice_status_speaking)
    val PAUSED: String get() = Lang.s(R.string.voice_status_paused)
    val ENDED: String get() = Lang.s(R.string.voice_status_ended)

    fun of(phase: Phase): String = when (phase) {
        Phase.IDLE -> STARTING
        Phase.LISTENING -> LISTENING
        Phase.THINKING -> THINKING
        Phase.SPEAKING -> SPEAKING
        Phase.PAUSED -> PAUSED
        Phase.ENDED -> ENDED
    }
}

object VoiceNoticeModel {
    /** Null: nothing to keep alive, the service stops. */
    fun of(talking: Boolean, wake: WakeState, phase: Phase = Phase.IDLE, headsUp: Boolean = false): VoiceNotice? = when {
        talking -> VoiceNotice(LiveStatusText.of(phase), listOf(ServiceAction.END), headsUp)
        wake == WakeState.LISTENING -> VoiceNotice(Lang.s(R.string.voice_notice_wake_listening), listOf(ServiceAction.PAUSE, ServiceAction.OFF))
        wake == WakeState.PAUSED -> VoiceNotice(Lang.s(R.string.voice_notice_wake_paused), listOf(ServiceAction.RESUME, ServiceAction.OFF))
        wake == WakeState.WAITING_FOR_CHARGER -> VoiceNotice(Lang.s(R.string.voice_notice_wake_charger), listOf(ServiceAction.OFF))
        wake == WakeState.UNAVAILABLE -> VoiceNotice(Lang.s(R.string.voice_notice_wake_unavailable), listOf(ServiceAction.OFF))
        else -> null
    }
}

/** What to show now: [notice] under [id]; [fresh] = a new notification (so it may pop up), otherwise the line is only updated. */
data class LineUpdate(val notice: VoiceNotice, val id: Int, val fresh: Boolean)

/**
 * Decides the single status line of the foreground service (0.9.9). A conversation that starts while the app is not on screen gets
 * its line on the pop-up channel under its own id: that is a new notification, so it pops up exactly once, and the phase changes
 * only update it (same id, only-alert-once). A conversation that starts while the app is on screen keeps the quiet line. When the
 * conversation is over the line goes back to the quiet one. Pure logic, main thread only.
 */
class LiveStatusTracker {
    private var headsUp: Boolean? = null
    private var lastId: Int? = null

    fun update(talking: Boolean, wake: WakeState, phase: Phase, appVisible: Boolean): LineUpdate? {
        if (!talking) headsUp = null
        val popUp = if (talking) headsUp ?: (!appVisible).also { headsUp = it } else false
        val notice = VoiceNoticeModel.of(talking, wake, phase, popUp)
        if (notice == null) { lastId = null; return null }
        val id = VoiceNotifications.idOf(notice)
        val fresh = id != lastId
        lastId = id
        return LineUpdate(notice, id, fresh)
    }
}

object VoiceChannels {
    /** The permanent line of the foreground service. Quiet. */
    const val SERVICE = "voice_service"

    /** "Entsperren, um mit Kiro zu reden" and "Gespräch beendet": heard once through our own sound, so the channel itself is silent. */
    const val HINT = "voice_hint"

    /** 0.9.9: the status line of a conversation that started without the app on screen. Pops up (high), but makes no sound of its own. */
    const val LIVE = "voice_live"

    /** Idempotent: callable again after a language switch (the channel names and descriptions are updated in place). */
    fun create(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(SERVICE, Lang.s(R.string.voice_channel_service_name), NotificationManager.IMPORTANCE_LOW).apply {
                    description = Lang.s(R.string.voice_channel_service_desc)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    setShowBadge(false)
                },
                NotificationChannel(LIVE, Lang.s(R.string.voice_channel_live_name), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = Lang.s(R.string.voice_channel_live_desc)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
                NotificationChannel(HINT, Lang.s(R.string.voice_channel_hint_name), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = Lang.s(R.string.voice_channel_hint_desc)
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

    /** The pop-up line of a live conversation: a different id from [SERVICE_ID], so each start is a new notification. */
    const val LIVE_ID = 4
    const val ENDED_ID = 9202
    const val UNLOCK_ID = 9200
    const val PROBLEM_ID = 9201
    const val REOPEN_ID = 9203

    fun idOf(notice: VoiceNotice): Int = if (notice.headsUp) LIVE_ID else SERVICE_ID

    private val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun openApp(context: Context, code: Int, intent: Intent): PendingIntent = PendingIntent.getActivity(context, code, intent, flags)

    private fun publicVersion(context: Context, channel: String, title: String): Notification =
        NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_stat_kiro).setContentTitle(title).build()

    fun service(context: Context, notice: VoiceNotice): Notification {
        val channel = if (notice.headsUp) VoiceChannels.LIVE else VoiceChannels.SERVICE
        val b = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(notice.title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            // Not setSilent() on the pop-up: androidx puts silent notifications into a "silent" group with
            // GROUP_ALERT_SUMMARY, and SystemUI never pops up a group child (suppressAlertingDueToGrouping).
            // The voice_live channel itself has no sound and no vibration, so the pop-up stays quiet anyway.
            .apply { if (!notice.headsUp) setSilent(true) }
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            // On the lock screen only the headline: no conversation content ever goes into this notification.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(context, channel, notice.title))
            .setContentIntent(openApp(context, 30, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)))
        if (notice.headsUp) {
            // Without this Android 12+ may hold the line back for ten seconds; the whole point is that it shows at once.
            b.setPriority(NotificationCompat.PRIORITY_HIGH).setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        }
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

    /** After an automatic update (0.16): the app has to be opened once before the microphone may listen for "Hey Kiro" again. */
    fun reopen(context: Context): Notification {
        val text = Lang.s(R.string.update_wake_reopen)
        return NotificationCompat.Builder(context, VoiceChannels.HINT)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(text)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(context, VoiceChannels.HINT, text))
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(openApp(context, REOPEN_ID, Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)))
            .build()
    }

    /** "Live-Gespräch beendet": a quiet fixed line for a few seconds, only when the conversation ended out of sight. */
    fun ended(context: Context): Notification =
        NotificationCompat.Builder(context, VoiceChannels.HINT)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(LiveStatusText.ENDED)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(context, VoiceChannels.HINT, LiveStatusText.ENDED))
            .setAutoCancel(true)
            .setTimeoutAfter(ENDED_MS)
            .setSilent(true)
            .setContentIntent(openApp(context, 33, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)))
            .build()

    const val ENDED_MS = 4_000L

    val UNLOCK_TEXT: String get() = Lang.s(R.string.voice_notice_unlock)
    val PROBLEM_TITLE: String get() = Lang.s(R.string.voice_notice_problem_title)

    fun problem(context: Context, text: String): Notification =
        NotificationCompat.Builder(context, VoiceChannels.HINT)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(PROBLEM_TITLE)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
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
    private val status = LiveStatusTracker()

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
        val line = container?.let { status.update(it.talk.active, it.wake.state.value, it.talk.state.value.ui.phase, it.appVisible) }
        if (container == null || line == null) {
            // Nothing to keep alive. A service started for the foreground must still enter it once before it may stop.
            runCatching { enterForeground(VoiceNotifications.service(this, VoiceNotice("Kiro", emptyList()))) }
            leave()
            return START_NOT_STICKY
        }
        try {
            enterForeground(VoiceNotifications.service(this, line.notice), line.id)
            if (line.id != VoiceNotifications.LIVE_ID) runCatching { getSystemService(NotificationManager::class.java).cancel(VoiceNotifications.LIVE_ID) }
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
        container.wakeServiceResumed()
        return START_NOT_STICKY
    }

    private fun watchState(s: CoroutineScope, container: app.kiro.AppContainer) {
        s.launch {
            combine(container.talk.state, container.wake.state) { t, w -> t to w }.collect { (t, wake) ->
                val line = status.update(t.active, wake, t.ui.phase, container.appVisible)
                if (line == null) {
                    leave()
                } else {
                    publish(line)
                    holdWakeLock(t.active || wake == WakeState.LISTENING, s)
                }
            }
        }
    }

    /**
     * A new line (the conversation began or ended) goes in as the foreground notification of its own id: that is what pops up, once, and
     * Android drops the old line by itself. A phase change only updates the line that is there.
     */
    private fun publish(line: LineUpdate) {
        val n = VoiceNotifications.service(this, line.notice)
        val nm = getSystemService(NotificationManager::class.java)
        if (line.fresh) {
            runCatching { enterForeground(n, line.id) }.onFailure { return }
            // Android removes the previous foreground line when the id changes; this only makes sure no stale pop-up line is left.
            if (line.id != VoiceNotifications.LIVE_ID) runCatching { nm.cancel(VoiceNotifications.LIVE_ID) }
            if (line.id != VoiceNotifications.SERVICE_ID) runCatching { nm.cancel(VoiceNotifications.SERVICE_ID) }
        } else {
            runCatching { nm.notify(line.id, n) }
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

    private fun enterForeground(n: Notification, id: Int = VoiceNotifications.SERVICE_ID) {
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        ServiceCompat.startForeground(this, id, n, type)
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
    override fun ready() = tone(ToneGenerator.TONE_PROP_BEEP, 120)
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
    /** A permission grant alone does not mean this notification can actually appear. */
    fun canReopen(): Boolean = runCatching {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        val channel = nm.getNotificationChannel(VoiceChannels.HINT) ?: return false
        allowed() && manager.areNotificationsEnabled() && !nm.areNotificationsPaused() &&
            channel.importance != NotificationManager.IMPORTANCE_NONE &&
            channel.group?.let { nm.getNotificationChannelGroup(it)?.isBlocked } != true
    }.getOrDefault(false)

    override fun reopen() {
        if (canReopen()) post(VoiceNotifications.REOPEN_ID, VoiceNotifications.reopen(context))
    }

    fun clearReopen() { runCatching { manager.cancel(VoiceNotifications.REOPEN_ID) } }
    override fun ended() = post(VoiceNotifications.ENDED_ID, VoiceNotifications.ended(context))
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
