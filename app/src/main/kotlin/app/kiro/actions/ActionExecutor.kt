package app.kiro.actions

import android.content.Intent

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
    /** [text] is the confirmation line ("⏱ Timer 10 min gestellt"). */
    data class Done(val text: String) : ActionOutcome

    data class Failed(val text: String) : ActionOutcome

    /** "Nicht stören" needs the access the user grants in the system settings. */
    data object NeedsDndAccess : ActionOutcome
}

/** Carries out one validated action on [phone]. Never throws; no network, no waiting. */
class ActionExecutor(private val phone: PhoneControl) {
    fun execute(a: PhoneAction): ActionOutcome = try {
        run(a)
    } catch (e: Exception) {
        ActionOutcome.Failed("${ActionText.title(a)} ging nicht")
    }

    private fun run(a: PhoneAction): ActionOutcome = when (a) {
        is PhoneAction.Torch ->
            if (phone.setTorch(a.on)) done(a) else ActionOutcome.Failed("Die Taschenlampe lässt sich nicht schalten")
        is PhoneAction.Media ->
            if (phone.mediaKey(a.cmd)) done(a) else ActionOutcome.Failed("Die Wiedergabe lässt sich nicht steuern")
        is PhoneAction.Dnd -> when {
            !phone.dndAccessGranted() -> ActionOutcome.NeedsDndAccess
            phone.setDnd(a.on, a.minutes) -> done(a)
            else -> ActionOutcome.Failed("„Nicht stören“ lässt sich nicht schalten")
        }
        is PhoneAction.OpenApp -> when (val m = ActionIntents.resolve(a.app, phone.launcherApps())) {
            is AppMatch.Found -> if (phone.startFirst(listOf(ActionIntents.launch(m.app)))) ActionOutcome.Done("App „${m.app.label}“ geöffnet") else ActionOutcome.Failed("App „${a.app}“ lässt sich nicht öffnen")
            AppMatch.NotFound -> ActionOutcome.Failed("App „${a.app}“ nicht gefunden")
            AppMatch.Ambiguous -> ActionOutcome.Failed("App „${a.app}“ ist nicht eindeutig")
        }
        is PhoneAction.Timer, is PhoneAction.Alarm, is PhoneAction.Navigate, is PhoneAction.OpenUrl, is PhoneAction.Dial, is PhoneAction.SmsDraft ->
            if (phone.startFirst(ActionIntents.candidates(a))) done(a) else ActionOutcome.Failed(noApp(a))
    }

    private fun done(a: PhoneAction) = ActionOutcome.Done(ActionText.done(a))

    private fun noApp(a: PhoneAction) = when (a) {
        is PhoneAction.Timer, is PhoneAction.Alarm -> "Keine Uhr-App gefunden"
        is PhoneAction.Navigate -> "Keine Karten-App gefunden"
        is PhoneAction.OpenUrl -> "Kein Browser gefunden"
        is PhoneAction.Dial -> "Keine Telefon-App gefunden"
        is PhoneAction.SmsDraft -> "Keine Nachrichten-App gefunden"
        else -> "${ActionText.title(a)} ging nicht"
    }
}
