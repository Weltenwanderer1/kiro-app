package app.kiro.actions

/** How an action ended up; the inbox shows it as a small label. [code] is what the inbox file stores. */
enum class ActionStatus(val code: String, val label: String) {
    Pending("pending", "Wartet auf dich"),
    Done("done", "Ausgeführt"),
    Declined("declined", "Abgelehnt"),
    Expired("expired", "Abgelaufen"),
    Failed("failed", "Fehlgeschlagen"),
    Ignored("ignored", "Ignoriert"),
    Invalid("invalid", "Ungültig");

    companion object {
        fun of(code: String?) = entries.firstOrNull { it.code == code }
    }
}

/** German wording of the actions: what Kiro asks (dialog, notification, inbox) and what the little confirmation says afterwards. */
object ActionText {
    private const val MAX_SHOWN = 300

    fun title(a: PhoneAction): String = when (a) {
        is PhoneAction.Timer -> "Timer"
        is PhoneAction.Alarm -> "Wecker"
        is PhoneAction.Navigate -> "Navigation"
        is PhoneAction.OpenApp -> "App öffnen"
        is PhoneAction.Torch -> "Taschenlampe"
        is PhoneAction.Media -> "Wiedergabe"
        is PhoneAction.OpenUrl -> "Link öffnen"
        is PhoneAction.Dial -> "Telefonnummer wählen"
        is PhoneAction.SmsDraft -> "SMS-Entwurf"
        is PhoneAction.Dnd -> "Nicht stören"
    }

    /** What would happen, as a sentence for the question ("Kiro möchte: …"). Shows everything the user must see before saying yes. */
    fun ask(a: PhoneAction): String = when (a) {
        is PhoneAction.Timer -> "Timer ${duration(a.seconds)}${labelPart(a.label)} stellen"
        is PhoneAction.Alarm -> "Wecker auf ${time(a.hour, a.minute)}${days(a.days)}${labelPart(a.label)} stellen"
        is PhoneAction.Navigate -> "Navigation ${modeText(a.mode)}nach ${shown(a.to)} starten"
        is PhoneAction.OpenApp -> "App „${shown(a.app)}“ öffnen"
        is PhoneAction.Torch -> if (a.on) "Taschenlampe einschalten" else "Taschenlampe ausschalten"
        is PhoneAction.Media -> "Wiedergabe: ${mediaText(a.cmd)}"
        is PhoneAction.OpenUrl -> "Diesen Link im Browser öffnen:\n${shown(a.url)}"
        is PhoneAction.Dial -> "Das Wählfeld mit ${a.number} öffnen (es wird nicht angerufen)"
        is PhoneAction.SmsDraft -> "SMS-Entwurf an ${a.to} öffnen (es wird nichts gesendet):\n„${shown(a.text)}“"
        is PhoneAction.Dnd -> if (a.on) "„Nicht stören“ einschalten${a.minutes?.let { " für ${minutes(it)}" } ?: ""}" else "„Nicht stören“ ausschalten"
    }

    /** The result line after it ran (snackbar, inbox). */
    fun done(a: PhoneAction): String = when (a) {
        is PhoneAction.Timer -> "⏱ Timer ${duration(a.seconds)}${labelPart(a.label)} gestellt"
        is PhoneAction.Alarm -> "⏰ Wecker ${time(a.hour, a.minute)}${days(a.days)}${labelPart(a.label)} gestellt"
        is PhoneAction.Navigate -> "🧭 Navigation nach ${shown(a.to)} gestartet"
        is PhoneAction.OpenApp -> "App „${shown(a.app)}“ geöffnet"
        is PhoneAction.Torch -> if (a.on) "🔦 Taschenlampe an" else "🔦 Taschenlampe aus"
        is PhoneAction.Media -> "⏯ Wiedergabe: ${mediaText(a.cmd)}"
        is PhoneAction.OpenUrl -> "Link geöffnet"
        is PhoneAction.Dial -> "Wählfeld mit ${a.number} geöffnet"
        is PhoneAction.SmsDraft -> "SMS-Entwurf an ${a.to} geöffnet"
        is PhoneAction.Dnd -> if (a.on) "„Nicht stören“ ist an${a.minutes?.let { " (${minutes(it)})" } ?: ""}" else "„Nicht stören“ ist aus"
    }

    /** What the inbox keeps of an action: no SMS text, no full URL, only what tells the entry apart. */
    fun summary(a: PhoneAction): String = when (a) {
        is PhoneAction.OpenUrl -> "Link öffnen: ${a.url.substringAfter("://").substringBefore('/').substringBefore('?').take(80)}"
        is PhoneAction.SmsDraft -> "SMS-Entwurf an ${a.to}"
        else -> ask(a)
    }

    /** "10 min", "1 h 30 min", "45 s". */
    fun duration(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        return buildList {
            if (h > 0) add("$h h")
            if (m > 0) add("$m min")
            if (s > 0 || (h == 0 && m == 0)) add("$s s")
        }.joinToString(" ")
    }

    private fun minutes(m: Int) = duration(m * 60)

    fun time(hour: Int, minute: Int) = String.format(java.util.Locale.ROOT, "%02d:%02d", hour, minute)

    private fun days(days: List<Weekday>) = if (days.isEmpty()) "" else " (${days.joinToString(", ") { it.wire.replaceFirstChar(Char::uppercase) }})"

    private fun labelPart(label: String) = if (label.isBlank()) "" else " „${shown(label)}“"

    private fun modeText(m: NavMode) = when (m) {
        NavMode.Drive -> "mit dem Auto "
        NavMode.Walk -> "zu Fuß "
        NavMode.Transit -> "mit Öffis "
        NavMode.Bike -> "mit dem Rad "
    }

    private fun mediaText(c: MediaCmd) = when (c) {
        MediaCmd.Play -> "Abspielen"
        MediaCmd.Pause -> "Pause"
        MediaCmd.Next -> "Nächster Titel"
        MediaCmd.Prev -> "Voriger Titel"
    }

    private fun shown(s: String) = if (s.length <= MAX_SHOWN) s else s.take(MAX_SHOWN) + "…"
}
