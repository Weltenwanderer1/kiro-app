package app.kiro.actions

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import java.util.Calendar

/** An app the launcher shows: the name the user knows, and where it starts. */
data class LauncherApp(val label: String, val packageName: String, val activity: String)

sealed interface AppMatch {
    data class Found(val app: LauncherApp) : AppMatch
    data object NotFound : AppMatch
    data object Ambiguous : AppMatch
}

/**
 * The Intents of the actions, built from validated values only. Nothing from the message becomes an Action, a class
 * or a package of an Intent: the Actions below are fixed (never `ACTION_CALL`), a launched app comes from the launcher
 * list of the phone, and the message only supplies data (a number, a URL, text, numbers).
 */
object ActionIntents {
    private const val MAPS_NAV = "google.navigation:q="

    /** Candidates in order; the first one some app on the phone can handle is started. Empty for types that need no Intent. */
    fun candidates(a: PhoneAction): List<Intent> = when (a) {
        is PhoneAction.Timer -> listOf(timer(a))
        is PhoneAction.Alarm -> listOf(alarm(a))
        is PhoneAction.Navigate -> navigate(a)
        is PhoneAction.OpenUrl -> listOf(Intent(Intent.ACTION_VIEW, Uri.parse(a.url)).addCategory(Intent.CATEGORY_BROWSABLE))
        // ACTION_DIAL only opens the dialer with the number typed in; ACTION_CALL (and its permission) never appears in the app.
        is PhoneAction.Dial -> listOf(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", a.number, null)))
        // ACTION_SENDTO smsto: opens the message app with a draft; the user sends it (or not). No SEND_SMS permission.
        is PhoneAction.SmsDraft -> listOf(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", a.to, null)).putExtra("sms_body", a.text))
        is PhoneAction.OpenApp, is PhoneAction.Torch, is PhoneAction.Media, is PhoneAction.Dnd -> emptyList()
    }

    /** All of them start a new task: the intent is started from a service-side context or from a transparent activity. */
    fun forStart(intent: Intent): Intent = intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun timer(a: PhoneAction.Timer): Intent = Intent(AlarmClock.ACTION_SET_TIMER)
        .putExtra(AlarmClock.EXTRA_LENGTH, a.seconds)
        .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        .apply { if (a.label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, a.label) }

    fun alarm(a: PhoneAction.Alarm): Intent = Intent(AlarmClock.ACTION_SET_ALARM)
        .putExtra(AlarmClock.EXTRA_HOUR, a.hour)
        .putExtra(AlarmClock.EXTRA_MINUTES, a.minute)
        .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        .apply {
            if (a.label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, a.label)
            if (a.days.isNotEmpty()) putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(a.days.map(::calendarDay)))
        }

    fun calendarDay(d: Weekday): Int = when (d) {
        Weekday.Mo -> Calendar.MONDAY
        Weekday.Di -> Calendar.TUESDAY
        Weekday.Mi -> Calendar.WEDNESDAY
        Weekday.Do -> Calendar.THURSDAY
        Weekday.Fr -> Calendar.FRIDAY
        Weekday.Sa -> Calendar.SATURDAY
        Weekday.So -> Calendar.SUNDAY
    }

    /**
     * Google Maps navigation for drive/walk/bike, the Maps directions page for transit (Maps does not navigate transit by
     * `google.navigation:`); a plain `geo:` search and the directions page in the browser as fallbacks, so a phone
     * without Google Maps still shows the place.
     */
    fun navigate(a: PhoneAction.Navigate): List<Intent> {
        val q = Uri.encode(a.to)
        val directions = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$q&travelmode=${travelMode(a.mode)}"))
        val geo = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$q"))
        return when (a.mode) {
            NavMode.Transit -> listOf(directions, geo)
            else -> listOf(Intent(Intent.ACTION_VIEW, Uri.parse("$MAPS_NAV$q&mode=${navMode(a.mode)}")), geo, directions)
        }
    }

    private fun navMode(m: NavMode) = when (m) {
        NavMode.Drive -> "d"
        NavMode.Walk -> "w"
        NavMode.Bike -> "b"
        NavMode.Transit -> "d" // never used: transit goes through the directions page
    }

    private fun travelMode(m: NavMode) = when (m) {
        NavMode.Drive -> "driving"
        NavMode.Walk -> "walking"
        NavMode.Bike -> "bicycling"
        NavMode.Transit -> "transit"
    }

    /** The launch Intent of an installed launcher app (explicit component: the message never names a component). */
    fun launch(app: LauncherApp): Intent = Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)
        .setComponent(ComponentName(app.packageName, app.activity))

    /**
     * [name] against the apps of the launcher: the label ignoring case and surrounding blanks, or a package name that is
     * itself in the list. Exactly one app must match, otherwise nothing is started.
     */
    fun resolve(name: String, apps: List<LauncherApp>): AppMatch {
        val wanted = name.trim().lowercase().replace(Regex("\\s+"), " ")
        val byLabel = apps.filter { it.label.trim().lowercase().replace(Regex("\\s+"), " ") == wanted }.distinctBy { it.packageName }
        if (byLabel.size == 1) return AppMatch.Found(byLabel.single())
        if (byLabel.size > 1) return AppMatch.Ambiguous
        val byPackage = apps.filter { it.packageName.equals(name.trim(), ignoreCase = false) }.distinctBy { it.packageName }
        return if (byPackage.size == 1) AppMatch.Found(byPackage.single()) else AppMatch.NotFound
    }
}
