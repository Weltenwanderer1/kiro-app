package app.kiro.actions

import androidx.annotation.StringRes
import app.kiro.R
import app.kiro.i18n.Lang

/** How an action ended up; the inbox shows it as a small label. [code] is what the inbox file stores. */
enum class ActionStatus(val code: String, @StringRes val labelRes: Int) {
    Pending("pending", R.string.act_status_pending),
    Done("done", R.string.act_status_done),
    Declined("declined", R.string.act_status_declined),
    Expired("expired", R.string.act_status_expired),
    Failed("failed", R.string.act_status_failed),
    Ignored("ignored", R.string.act_status_ignored),
    Invalid("invalid", R.string.act_status_invalid);

    /** The label in the active language, resolved each time it is read (so it follows a language switch). */
    val label: String get() = Lang.s(labelRes)

    companion object {
        fun of(code: String?) = entries.firstOrNull { it.code == code }
    }
}

/** Wording of the actions in the active language: what Kiro asks (dialog, notification, inbox) and what the little confirmation says afterwards. */
object ActionText {
    private const val MAX_SHOWN = 300

    fun title(a: PhoneAction): String = Lang.s(
        when (a) {
            is PhoneAction.Timer -> R.string.act_title_timer
            is PhoneAction.Alarm -> R.string.act_title_alarm
            is PhoneAction.Navigate -> R.string.act_title_navigate
            is PhoneAction.OpenApp -> R.string.act_title_open_app
            is PhoneAction.Torch -> R.string.act_title_torch
            is PhoneAction.Media -> R.string.act_title_media
            is PhoneAction.OpenUrl -> R.string.act_title_open_url
            is PhoneAction.Dial -> R.string.act_title_dial
            is PhoneAction.SmsDraft -> R.string.act_title_sms
            is PhoneAction.Dnd -> R.string.act_title_dnd
        },
    )

    /** What would happen, as a sentence for the question ("Kiro möchte: …"). Shows everything the user must see before saying yes. */
    fun ask(a: PhoneAction): String = when (a) {
        is PhoneAction.Timer -> Lang.s(R.string.act_ask_timer, duration(a.seconds), labelPart(a.label))
        is PhoneAction.Alarm -> Lang.s(R.string.act_ask_alarm, time(a.hour, a.minute), days(a.days), labelPart(a.label))
        is PhoneAction.Navigate -> Lang.s(
            when (a.mode) {
                NavMode.Drive -> R.string.act_ask_navigate_drive
                NavMode.Walk -> R.string.act_ask_navigate_walk
                NavMode.Transit -> R.string.act_ask_navigate_transit
                NavMode.Bike -> R.string.act_ask_navigate_bike
            },
            shown(a.to),
        )
        is PhoneAction.OpenApp -> Lang.s(R.string.act_ask_open_app, shown(a.app))
        is PhoneAction.Torch -> Lang.s(if (a.on) R.string.act_ask_torch_on else R.string.act_ask_torch_off)
        is PhoneAction.Media -> Lang.s(R.string.act_ask_media, mediaText(a.cmd))
        is PhoneAction.OpenUrl -> Lang.s(R.string.act_ask_open_url, shown(a.url))
        is PhoneAction.Dial -> Lang.s(R.string.act_ask_dial, a.number)
        is PhoneAction.SmsDraft -> Lang.s(R.string.act_ask_sms, a.to, shown(a.text))
        is PhoneAction.Dnd -> when {
            !a.on -> Lang.s(R.string.act_ask_dnd_off)
            a.minutes != null -> Lang.s(R.string.act_ask_dnd_on_for, minutes(a.minutes))
            else -> Lang.s(R.string.act_ask_dnd_on)
        }
    }

    /** The result line after it ran (snackbar, inbox). */
    fun done(a: PhoneAction): String = when (a) {
        is PhoneAction.Timer -> Lang.s(R.string.act_done_timer, duration(a.seconds), labelPart(a.label))
        is PhoneAction.Alarm -> Lang.s(R.string.act_done_alarm, time(a.hour, a.minute), days(a.days), labelPart(a.label))
        is PhoneAction.Navigate -> Lang.s(R.string.act_done_navigate, shown(a.to))
        is PhoneAction.OpenApp -> Lang.s(R.string.act_done_open_app, shown(a.app))
        is PhoneAction.Torch -> Lang.s(if (a.on) R.string.act_done_torch_on else R.string.act_done_torch_off)
        is PhoneAction.Media -> Lang.s(R.string.act_done_media, mediaText(a.cmd))
        is PhoneAction.OpenUrl -> Lang.s(R.string.act_done_open_url)
        is PhoneAction.Dial -> Lang.s(R.string.act_done_dial, a.number)
        is PhoneAction.SmsDraft -> Lang.s(R.string.act_done_sms, a.to)
        is PhoneAction.Dnd -> when {
            !a.on -> Lang.s(R.string.act_done_dnd_off)
            a.minutes != null -> Lang.s(R.string.act_done_dnd_on_for, minutes(a.minutes))
            else -> Lang.s(R.string.act_done_dnd_on)
        }
    }

    /** What the inbox keeps of an action: no SMS text, no full URL, only what tells the entry apart. */
    fun summary(a: PhoneAction): String = when (a) {
        is PhoneAction.OpenUrl -> Lang.s(R.string.act_summary_open_url, a.url.substringAfter("://").substringBefore('/').substringBefore('?').take(80))
        is PhoneAction.SmsDraft -> Lang.s(R.string.act_summary_sms, a.to)
        else -> ask(a)
    }

    /** "10 min", "1 h 30 min", "45 s". */
    fun duration(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        return buildList {
            if (h > 0) add(Lang.s(R.string.act_unit_hours, h))
            if (m > 0) add(Lang.s(R.string.act_unit_minutes, m))
            if (s > 0 || (h == 0 && m == 0)) add(Lang.s(R.string.act_unit_seconds, s))
        }.joinToString(" ")
    }

    private fun minutes(m: Int) = duration(m * 60)

    /** 24-hour clock in every language ("07:30"): the same digits the clock app gets. */
    fun time(hour: Int, minute: Int) = String.format(java.util.Locale.ROOT, "%02d:%02d", hour, minute)

    private fun days(days: List<Weekday>) = if (days.isEmpty()) "" else " (${days.joinToString(", ") { weekdayName(it) }})"

    /** The short weekday name in the active language ("Mo" in German); the server's wire value stays German ([Weekday.wire]). */
    fun weekdayName(d: Weekday): String = Lang.s(
        when (d) {
            Weekday.Mo -> R.string.act_weekday_mo
            Weekday.Di -> R.string.act_weekday_di
            Weekday.Mi -> R.string.act_weekday_mi
            Weekday.Do -> R.string.act_weekday_do
            Weekday.Fr -> R.string.act_weekday_fr
            Weekday.Sa -> R.string.act_weekday_sa
            Weekday.So -> R.string.act_weekday_so
        },
    )

    private fun labelPart(label: String) = if (label.isBlank()) "" else " " + Lang.s(R.string.act_quoted, shown(label))

    private fun mediaText(c: MediaCmd) = Lang.s(
        when (c) {
            MediaCmd.Play -> R.string.act_media_play
            MediaCmd.Pause -> R.string.act_media_pause
            MediaCmd.Next -> R.string.act_media_next
            MediaCmd.Prev -> R.string.act_media_prev
        },
    )

    private fun shown(s: String) = if (s.length <= MAX_SHOWN) s else s.take(MAX_SHOWN) + "…"
}
