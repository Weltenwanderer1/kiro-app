package app.kiro.actions

import android.content.Intent
import app.kiro.R
import app.kiro.i18n.Lang

/** What the phone can be asked to do; tests swap in a fake. Every method answers instead of throwing. */
interface PhoneControl {
    /** Starts the first of [candidates] that some app handles. False when none does. */
    fun startFirst(candidates: List<Intent>): Boolean

    fun setTorch(on: Boolean): Boolean

    fun mediaKey(cmd: MediaCmd): Boolean

    fun dndAccessGranted(): Boolean

    /** [minutes] null: until switched off. False if Android refused. */
    fun setDnd(on: Boolean, minutes: Int?): Boolean

    fun launcherApps(): List<LauncherApp>
}

sealed interface ActionOutcome {
    /** [text] is the confirmation line (e.g. "⏱ Timer 10 min set"). */
    data class Done(val text: String) : ActionOutcome

    data class Failed(val text: String) : ActionOutcome

    /** "Do not disturb" needs the access the user grants in the system settings. */
    data object NeedsDndAccess : ActionOutcome
}

/** Carries out one validated action on [phone]. Never throws; no network, no waiting. */
class ActionExecutor(private val phone: PhoneControl) {
    fun execute(a: PhoneAction): ActionOutcome = try {
        run(a)
    } catch (e: Exception) {
        ActionOutcome.Failed(Lang.s(R.string.act_fail_generic, ActionText.title(a)))
    }

    private fun run(a: PhoneAction): ActionOutcome = when (a) {
        is PhoneAction.Torch ->
            if (phone.setTorch(a.on)) done(a) else ActionOutcome.Failed(Lang.s(R.string.act_fail_torch))
        is PhoneAction.Media ->
            if (phone.mediaKey(a.cmd)) done(a) else ActionOutcome.Failed(Lang.s(R.string.act_fail_media))
        is PhoneAction.Dnd -> when {
            !phone.dndAccessGranted() -> ActionOutcome.NeedsDndAccess
            phone.setDnd(a.on, a.minutes) -> done(a)
            else -> ActionOutcome.Failed(Lang.s(R.string.act_fail_dnd))
        }
        is PhoneAction.OpenApp -> when (val m = ActionIntents.resolve(a.app, phone.launcherApps())) {
            is AppMatch.Found ->
                if (phone.startFirst(listOf(ActionIntents.launch(m.app)))) ActionOutcome.Done(Lang.s(R.string.act_done_open_app, m.app.label))
                else ActionOutcome.Failed(Lang.s(R.string.act_fail_app_open, a.app))
            AppMatch.NotFound -> ActionOutcome.Failed(Lang.s(R.string.act_fail_app_not_found, a.app))
            AppMatch.Ambiguous -> ActionOutcome.Failed(Lang.s(R.string.act_fail_app_ambiguous, a.app))
        }
        is PhoneAction.Timer, is PhoneAction.Alarm, is PhoneAction.Navigate, is PhoneAction.OpenUrl, is PhoneAction.Dial, is PhoneAction.SmsDraft ->
            if (phone.startFirst(ActionIntents.candidates(a))) done(a) else ActionOutcome.Failed(noApp(a))
    }

    private fun done(a: PhoneAction) = ActionOutcome.Done(ActionText.done(a))

    private fun noApp(a: PhoneAction) = when (a) {
        is PhoneAction.Timer, is PhoneAction.Alarm -> Lang.s(R.string.act_fail_no_clock)
        is PhoneAction.Navigate -> Lang.s(R.string.act_fail_no_maps)
        is PhoneAction.OpenUrl -> Lang.s(R.string.act_fail_no_browser)
        is PhoneAction.Dial -> Lang.s(R.string.act_fail_no_phone)
        is PhoneAction.SmsDraft -> Lang.s(R.string.act_fail_no_messages)
        else -> Lang.s(R.string.act_fail_generic, ActionText.title(a))
    }
}
