package app.kiro.wake

import androidx.annotation.StringRes
import app.kiro.R
import app.kiro.i18n.Lang

/** The words for a [WakeState], used by the settings line. */
object WakeStatusText {
    fun settingsLine(state: WakeState, enabled: Boolean): String = when {
        !enabled -> Lang.s(R.string.wake_status_off)
        state == WakeState.LISTENING -> Lang.s(R.string.wake_status_listening)
        state == WakeState.WAITING_FOR_CHARGER -> Lang.s(R.string.wake_status_waiting_charger)
        state == WakeState.PAUSED -> Lang.s(R.string.wake_status_paused)
        state == WakeState.CONVERSATION -> Lang.s(R.string.wake_status_conversation)
        state == WakeState.UNAVAILABLE -> Lang.s(R.string.wake_status_unavailable)
        else -> Lang.s(R.string.wake_status_signed_out)
    }

    /** The one reason (or "Hört zu") shown in the settings, with the button that fixes it, if there is one. */
    fun diagnose(f: WakeFacts): WakeDiagnosis = when {
        !f.enabled -> WakeDiagnosis(WakeWhy.OFF, Lang.s(R.string.wake_status_off))
        !f.signedIn -> WakeDiagnosis(WakeWhy.SIGNED_OUT, Lang.s(R.string.wake_status_signed_out))
        f.conversation -> WakeDiagnosis(WakeWhy.CONVERSATION, Lang.s(R.string.wake_diag_conversation))
        !f.micAllowed -> WakeDiagnosis(WakeWhy.NO_MIC_PERMISSION, Lang.s(R.string.wake_diag_no_mic), WakeFix.MIC_PERMISSION)
        f.engineFailed -> WakeDiagnosis(
            WakeWhy.ENGINE_ERROR,
            Lang.s(R.string.wake_diag_engine_failed, f.lastFailure?.trimEnd('.') ?: Lang.s(R.string.wake_diag_engine_failed_default)),
            WakeFix.RETRY,
        )
        f.paused -> WakeDiagnosis(WakeWhy.PAUSED, Lang.s(R.string.wake_status_paused), WakeFix.RESUME)
        f.mode == WakeMode.CHARGING && !f.charging -> WakeDiagnosis(
            WakeWhy.WAITING_FOR_CHARGER, Lang.s(R.string.wake_diag_charger), WakeFix.ALWAYS_MODE,
        )
        !f.serviceRunning && !f.appVisible -> WakeDiagnosis(
            WakeWhy.NEEDS_APP_OPEN, Lang.s(R.string.wake_diag_needs_app_open),
        )
        !f.serviceRunning && !f.notificationsAllowed -> WakeDiagnosis(
            WakeWhy.NOTIFICATIONS_OFF, Lang.s(R.string.wake_diag_notifications_off), WakeFix.NOTIFICATIONS,
        )
        !f.serviceRunning -> WakeDiagnosis(WakeWhy.SERVICE_STARTING, Lang.s(R.string.wake_diag_service_starting), WakeFix.RETRY)
        f.testing -> WakeDiagnosis(WakeWhy.TESTING, Lang.s(R.string.wake_diag_testing))
        f.keyboardOpen -> WakeDiagnosis(WakeWhy.KEYBOARD, Lang.s(R.string.wake_diag_keyboard))
        !f.notificationsAllowed -> WakeDiagnosis(WakeWhy.LISTENING, Lang.s(R.string.wake_diag_listening_no_notifications), WakeFix.NOTIFICATIONS)
        else -> WakeDiagnosis(WakeWhy.LISTENING, Lang.s(R.string.wake_status_listening))
    }
}

/** Why "Hey Kiro" is (not) listening. */
enum class WakeWhy { OFF, SIGNED_OUT, CONVERSATION, NO_MIC_PERMISSION, ENGINE_ERROR, PAUSED, WAITING_FOR_CHARGER, NEEDS_APP_OPEN, NOTIFICATIONS_OFF, SERVICE_STARTING, TESTING, KEYBOARD, LISTENING }

/** The button next to the reason: what the user can do about it. */
enum class WakeFix(@StringRes private val labelRes: Int) {
    MIC_PERMISSION(R.string.wake_fix_mic_permission),
    RETRY(R.string.wake_fix_retry),
    RESUME(R.string.wake_fix_resume),
    ALWAYS_MODE(R.string.wake_fix_always_mode),
    NOTIFICATIONS(R.string.wake_fix_notifications);

    /** The button text in the app language. */
    val label: String get() = Lang.s(labelRes)
}

data class WakeDiagnosis(val why: WakeWhy, val text: String, val fix: WakeFix? = null)

/** Everything the reason is made of; the controller fills it, the tests set it. */
data class WakeFacts(
    val enabled: Boolean,
    val signedIn: Boolean,
    val conversation: Boolean,
    val micAllowed: Boolean,
    /** The engine or the microphone failed several times in a row. */
    val engineFailed: Boolean,
    val lastFailure: String?,
    val paused: Boolean,
    val mode: WakeMode,
    val charging: Boolean,
    /** The microphone foreground service is up. */
    val serviceRunning: Boolean,
    val appVisible: Boolean,
    val notificationsAllowed: Boolean,
    val testing: Boolean,
    /** The soft keyboard is open: its voice typing gets the microphone. */
    val keyboardOpen: Boolean = false,
)
