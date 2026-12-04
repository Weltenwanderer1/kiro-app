package app.kiro.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object Format {
    private val time = DateTimeFormatter.ofPattern("HH:mm", Locale.GERMAN)
    private val day = DateTimeFormatter.ofPattern("d. MMM", Locale.GERMAN)
    private val dayYear = DateTimeFormatter.ofPattern("d. MMM yyyy", Locale.GERMAN)

    /** "14:03" today, "gestern", "Mo" within the week, else "2. Dez". [epochSeconds] is the gateway's float time. */
    fun whenShort(epochSeconds: Double?, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
        if (epochSeconds == null || epochSeconds <= 0) return ""
        val t = Instant.ofEpochMilli((epochSeconds * 1000).toLong()).atZone(zone)
        val today = LocalDate.ofInstant(now, zone)
        val d = t.toLocalDate()
        val diff = today.toEpochDay() - d.toEpochDay()
        return when {
            diff == 0L -> time.format(t)
            diff == 1L -> "gestern"
            diff in 2..6 -> t.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale.GERMAN).trimEnd('.')
            d.year == today.year -> day.format(t)
            else -> dayYear.format(t)
        }
    }

    fun fileSize(bytes: Long): String = when {
        bytes < 0 -> ""
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format(Locale.GERMAN, "%.1f MB", bytes / 1048576.0)
    }

    /** Label for a choice the server sends for an approval: its own wording stays the fallback. */
    fun approvalLabel(choice: String): String = when (choice) {
        "once" -> "Einmal erlauben"
        "session" -> "Für diese Sitzung"
        "always" -> "Immer erlauben"
        "deny" -> "Ablehnen"
        else -> choice
    }

    fun stripRecommended(choice: String): String = choice.removeSuffix(" (Recommended)").removeSuffix("(Recommended)").trimEnd()
    fun isRecommended(choice: String): Boolean = choice.contains("(Recommended)")
}
