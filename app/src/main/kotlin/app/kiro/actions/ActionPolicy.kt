package app.kiro.actions

/** What the phone does with an action that arrived, depending on what the user sees right now and on the two switches. */
sealed interface ActionDecision {
    /** Do it now. */
    data object RunNow : ActionDecision

    /** The app is open: ask in a dialog (Ausführen / Ablehnen). */
    data object AskInApp : ActionDecision

    /** Harmless, but Android blocks an Activity start from the background: a notification whose button runs it. */
    data object NotifyRun : ActionDecision

    /** Needs a yes: a notification with Ausführen / Ablehnen. */
    data object NotifyAsk : ActionDecision

    /** "Handy-Aktionen erlauben" is off: the inbox only says so. */
    data object Ignore : ActionDecision
}

object ActionPolicy {
    /**
     * [visible]: the app is on screen and not behind its own lock. [enabled]: "Handy-Aktionen erlauben".
     * [direct]: "Harmlose Aktionen direkt ausführen"; off means everything asks.
     */
    fun decide(action: PhoneAction, visible: Boolean, enabled: Boolean, direct: Boolean): ActionDecision = when {
        !enabled -> ActionDecision.Ignore
        action.needsConfirmation || !direct -> if (visible) ActionDecision.AskInApp else ActionDecision.NotifyAsk
        visible -> ActionDecision.RunNow
        !action.needsActivity -> ActionDecision.RunNow // torch and media keys work from the service
        else -> ActionDecision.NotifyRun
    }
}
