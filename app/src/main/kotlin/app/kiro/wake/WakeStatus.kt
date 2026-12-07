package app.kiro.wake

/** The words for a [WakeState], used by the settings line. */
object WakeStatusText {
    fun settingsLine(state: WakeState, enabled: Boolean): String = when {
        !enabled -> "Aus"
        state == WakeState.LISTENING -> "Hört zu"
        state == WakeState.WAITING_FOR_CHARGER -> "Wartet auf das Ladegerät"
        state == WakeState.PAUSED -> "Pausiert (Benachrichtigung: Weiter)"
        state == WakeState.CONVERSATION -> "Ein Gespräch läuft"
        state == WakeState.UNAVAILABLE -> "Nicht verfügbar – Mikrofon oder Erkennung funktioniert gerade nicht"
        else -> "Nicht angemeldet"
    }

    /** The one reason (or "Hört zu") shown in the settings, with the button that fixes it, if there is one. */
    fun diagnose(f: WakeFacts): WakeDiagnosis = when {
        !f.enabled -> WakeDiagnosis(WakeWhy.OFF, "Aus")
        !f.signedIn -> WakeDiagnosis(WakeWhy.SIGNED_OUT, "Nicht angemeldet")
        f.conversation -> WakeDiagnosis(WakeWhy.CONVERSATION, "Ein Gespräch läuft – danach hört Kiro wieder zu")
        !f.micAllowed -> WakeDiagnosis(WakeWhy.NO_MIC_PERMISSION, "Hört nicht zu: Kiro hat kein Recht aufs Mikrofon", WakeFix.MIC_PERMISSION)
        f.engineFailed -> WakeDiagnosis(
            WakeWhy.ENGINE_ERROR,
            "Hört nicht zu: " + (f.lastFailure?.trimEnd('.') ?: "die Erkennung oder das Mikrofon funktioniert gerade nicht"),
            WakeFix.RETRY,
        )
        f.paused -> WakeDiagnosis(WakeWhy.PAUSED, "Pausiert (Benachrichtigung: Weiter)", WakeFix.RESUME)
        f.mode == WakeMode.CHARGING && !f.charging -> WakeDiagnosis(
            WakeWhy.WAITING_FOR_CHARGER, "Hört nicht zu: wartet auf das Ladegerät („Nur beim Laden“)", WakeFix.ALWAYS_MODE,
        )
        !f.serviceRunning && !f.appVisible -> WakeDiagnosis(
            WakeWhy.NEEDS_APP_OPEN, "Hört nicht zu: nach dem Neustart des Handys wurde die App noch nicht geöffnet – einmal öffnen genügt",
        )
        !f.serviceRunning && !f.notificationsAllowed -> WakeDiagnosis(
            WakeWhy.NOTIFICATIONS_OFF, "Hört nicht zu: Mitteilungen sind für Kiro aus, der Hör-Dienst startet so nicht", WakeFix.NOTIFICATIONS,
        )
        !f.serviceRunning -> WakeDiagnosis(WakeWhy.SERVICE_STARTING, "Der Hör-Dienst startet gerade …", WakeFix.RETRY)
        f.testing -> WakeDiagnosis(WakeWhy.TESTING, "Der Test läuft – das Zuhören ist solange angehalten")
        f.keyboardOpen -> WakeDiagnosis(WakeWhy.KEYBOARD, "Die Tastatur ist offen – das Zuhören ist solange angehalten, damit ihr Mikrofon frei ist")
        !f.notificationsAllowed -> WakeDiagnosis(WakeWhy.LISTENING, "Hört zu (Mitteilungen sind aus: die Anzeige „Kiro hört zu“ fehlt)", WakeFix.NOTIFICATIONS)
        else -> WakeDiagnosis(WakeWhy.LISTENING, "Hört zu")
    }
}

/** Why "Hey Kiro" is (not) listening. */
enum class WakeWhy { OFF, SIGNED_OUT, CONVERSATION, NO_MIC_PERMISSION, ENGINE_ERROR, PAUSED, WAITING_FOR_CHARGER, NEEDS_APP_OPEN, NOTIFICATIONS_OFF, SERVICE_STARTING, TESTING, KEYBOARD, LISTENING }

/** The button next to the reason: what the user can do about it. */
enum class WakeFix(val label: String) {
    MIC_PERMISSION("Mikrofon-Recht in den Android-Einstellungen erlauben"),
    RETRY("Nochmal versuchen"),
    RESUME("Weiter"),
    ALWAYS_MODE("Auf „Immer“ stellen"),
    NOTIFICATIONS("Mitteilungen für Kiro erlauben"),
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
