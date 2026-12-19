package app.kiro.ui

import app.kiro.R
import app.kiro.i18n.Lang
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object Format {
    // The formatters follow the app language, so they are built per call (a language switch must show at once).
    private fun time(): DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Lang.locale())
    private fun day(): DateTimeFormatter = DateTimeFormatter.ofPattern(Lang.s(R.string.ui_date_day), Lang.locale())
    private fun dayYear(): DateTimeFormatter = DateTimeFormatter.ofPattern(Lang.s(R.string.ui_date_day_year), Lang.locale())

    /** "14:03" today, "yesterday", "Mo" within the week, else "2. Dez". [epochSeconds] is the gateway's float time. */
    fun whenShort(epochSeconds: Double?, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
        if (epochSeconds == null || epochSeconds <= 0) return ""
        val t = Instant.ofEpochMilli((epochSeconds * 1000).toLong()).atZone(zone)
        val today = now.atZone(zone).toLocalDate() // not LocalDate.ofInstant: that is API 34, the app runs from Android 12 (API 31)
        val d = t.toLocalDate()
        val diff = today.toEpochDay() - d.toEpochDay()
        return when {
            diff == 0L -> time().format(t)
            diff == 1L -> Lang.s(R.string.ui_yesterday)
            diff in 2..6 -> t.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Lang.locale()).trimEnd('.')
            d.year == today.year -> day().format(t)
            else -> dayYear().format(t)
        }
    }

    fun fileSize(bytes: Long): String = when {
        bytes < 0 -> ""
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format(Lang.locale(), "%.1f MB", bytes / 1048576.0)
    }

    /** Label for a choice the server sends for an approval: its own wording stays the fallback. */
    fun approvalLabel(choice: String): String = when (choice) {
        "once" -> Lang.s(R.string.ui_approval_once)
        "session" -> Lang.s(R.string.ui_approval_session)
        "always" -> Lang.s(R.string.ui_approval_always)
        "deny" -> Lang.s(R.string.ui_approval_deny)
        else -> choice
    }

    fun stripRecommended(choice: String): String = choice.removeSuffix(" (Recommended)").removeSuffix("(Recommended)").trimEnd()
    fun isRecommended(choice: String): Boolean = choice.contains("(Recommended)")
}
