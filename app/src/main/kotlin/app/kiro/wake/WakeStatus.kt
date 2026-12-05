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
}
