package app.kiro.actions

import android.content.Intent
import android.provider.AlarmClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

/** The Intents of every type: right action, right extras, and never a call. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActionIntentsTest {
    private fun action(raw: String) = (ActionParser.parse(raw) as ParsedAction.Valid).envelope.action

    @Test fun `timer uses the clock app, length in seconds, label, no clock screen`() {
        val i = ActionIntents.candidates(action(ActionFixtures.timer)).single()
        assertEquals(AlarmClock.ACTION_SET_TIMER, i.action)
        assertEquals(600, i.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
        assertEquals("Nudeln", i.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertTrue(i.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
        // no label: no message extra
        assertFalse(ActionIntents.candidates(action(ActionFixtures.timerNoLabel)).single().hasExtra(AlarmClock.EXTRA_MESSAGE))
    }

    @Test fun `alarm has hour minute label and the weekdays as Calendar constants`() {
        val i = ActionIntents.candidates(action(ActionFixtures.alarm)).single()
        assertEquals(AlarmClock.ACTION_SET_ALARM, i.action)
        assertEquals(6, i.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
        assertEquals(30, i.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
        assertEquals("Aufstehen", i.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertEquals(arrayListOf(Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY), i.getIntegerArrayListExtra(AlarmClock.EXTRA_DAYS))
        assertTrue(i.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
        val once = ActionIntents.candidates(action(ActionFixtures.alarmOnce)).single()
        assertFalse("an alarm without days has no days extra", once.hasExtra(AlarmClock.EXTRA_DAYS))
    }

    @Test fun `all seven weekdays map to Calendar`() {
        assertEquals(
            listOf(Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY, Calendar.SUNDAY),
            Weekday.entries.map(ActionIntents::calendarDay),
        )
    }

    @Test fun `navigation per mode goes to google navigation, transit to the directions page`() {
        fun first(mode: NavMode) = ActionIntents.navigate(PhoneAction.Navigate("Albertgasse 18, 1080 Wien", mode)).first()
        assertEquals("google.navigation:q=Albertgasse%2018%2C%201080%20Wien&mode=d", first(NavMode.Drive).dataString)
        assertEquals("google.navigation:q=Albertgasse%2018%2C%201080%20Wien&mode=w", first(NavMode.Walk).dataString)
        assertEquals("google.navigation:q=Albertgasse%2018%2C%201080%20Wien&mode=b", first(NavMode.Bike).dataString)
        val t = first(NavMode.Transit)
        assertEquals(Intent.ACTION_VIEW, t.action)
        assertTrue(t.dataString!!.startsWith("https://www.google.com/maps/dir/?api=1&destination="))
        assertTrue(t.dataString!!.endsWith("&travelmode=transit"))
    }

    @Test fun `navigation falls back to a geo search and the directions page`() {
        val c = ActionIntents.navigate(PhoneAction.Navigate("Wien", NavMode.Drive))
        assertEquals(3, c.size)
        assertEquals("geo:0,0?q=Wien", c[1].dataString)
        assertTrue(c[2].dataString!!.startsWith("https://www.google.com/maps/dir/"))
        assertEquals("geo first for transit's second", "geo:0,0?q=Wien", ActionIntents.navigate(PhoneAction.Navigate("Wien", NavMode.Transit))[1].dataString)
    }

    @Test fun `a destination cannot add parameters to the navigation url`() {
        val i = ActionIntents.navigate(PhoneAction.Navigate("Wien&mode=x#frag?q=2", NavMode.Walk)).first()
        assertEquals("google.navigation:q=Wien%26mode%3Dx%23frag%3Fq%3D2&mode=w", i.dataString)
    }

    @Test fun `open_url views exactly the url`() {
        val i = ActionIntents.candidates(action(ActionFixtures.openUrl)).single()
        assertEquals(Intent.ACTION_VIEW, i.action)
        assertEquals("https://example.org/a?b=c", i.dataString)
        assertTrue(i.categories.contains(Intent.CATEGORY_BROWSABLE))
        assertNull("no package or component from the message", i.component ?: i.`package`)
    }

    @Test fun `dial opens the dialer with the number and is never ACTION_CALL`() {
        val i = ActionIntents.candidates(action(ActionFixtures.dial)).single()
        assertEquals(Intent.ACTION_DIAL, i.action)
        assertEquals("tel", i.data?.scheme)
        assertEquals("+43 1 234567", i.data?.schemeSpecificPart)
    }

    @Test fun `sms draft is a SENDTO smsto with the text as body, no send`() {
        val i = ActionIntents.candidates(action(ActionFixtures.smsDraft)).single()
        assertEquals(Intent.ACTION_SENDTO, i.action)
        assertEquals("smsto", i.data?.scheme)
        assertEquals("+436641234567", i.data?.schemeSpecificPart)
        assertEquals("Hallo Käse", i.getStringExtra("sms_body"))
    }

    @Test fun `no action of any type ever builds ACTION_CALL or another call action`() {
        val forbidden = setOf(Intent.ACTION_CALL, "android.intent.action.CALL_PRIVILEGED", "android.intent.action.CALL_EMERGENCY", Intent.ACTION_ANSWER, "android.intent.action.SENDTO_SMS")
        for (raw in ActionFixtures.all) for (i in ActionIntents.candidates(action(raw))) assertFalse("${i.action}", i.action in forbidden)
        assertTrue(ActionIntents.candidates(PhoneAction.Dial("112")).none { it.action == Intent.ACTION_CALL })
    }

    @Test fun `types without an intent have none`() {
        for (a in listOf(PhoneAction.Torch(true), PhoneAction.Media(MediaCmd.Next), PhoneAction.Dnd(false, null), PhoneAction.OpenApp("x"))) assertTrue(a.type, ActionIntents.candidates(a).isEmpty())
    }

    @Test fun `the start flag is added to every intent`() {
        val i = ActionIntents.forStart(Intent(Intent.ACTION_VIEW))
        assertTrue(i.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    // ---- open_app ----

    private val apps = listOf(
        LauncherApp("Spotify", "com.spotify.music", "com.spotify.music.Main"),
        LauncherApp("Kamera", "com.sec.camera", "com.sec.camera.Main"),
        LauncherApp("Kamera", "org.other.camera", "org.other.Main"),
        LauncherApp("Uhr", "com.sec.clock", "com.sec.clock.A"),
        LauncherApp("Uhr", "com.sec.clock", "com.sec.clock.B"), // the same app with a second entry
        LauncherApp("Mein  Bank", "at.bank", "at.bank.Main"),
    )

    @Test fun `the label is matched ignoring case and blanks`() {
        for (n in listOf("Spotify", "spotify", " SPOTIFY ")) assertEquals(n, AppMatch.Found(apps[0]), ActionIntents.resolve(n, apps))
        assertEquals(AppMatch.Found(apps[5]), ActionIntents.resolve("mein bank", apps))
    }

    @Test fun `two apps with the same label are ambiguous, one app with two entries is not`() {
        assertEquals(AppMatch.Ambiguous, ActionIntents.resolve("Kamera", apps))
        assertTrue(ActionIntents.resolve("Uhr", apps) is AppMatch.Found)
    }

    @Test fun `unknown and partial names are not found`() {
        for (n in listOf("Spoti", "Netflix", "", "   ", "S")) assertEquals(n, AppMatch.NotFound, ActionIntents.resolve(n, apps))
    }

    @Test fun `a package name works only if it is an installed launcher app`() {
        assertEquals(AppMatch.Found(apps[0]), ActionIntents.resolve("com.spotify.music", apps))
        assertEquals(AppMatch.NotFound, ActionIntents.resolve("com.android.shell", apps))
        assertEquals(AppMatch.NotFound, ActionIntents.resolve("COM.SPOTIFY.MUSIC", apps))
    }

    @Test fun `the launch intent is explicit for the launcher entry`() {
        val i = ActionIntents.launch(apps[0])
        assertEquals(Intent.ACTION_MAIN, i.action)
        assertTrue(i.categories.contains(Intent.CATEGORY_LAUNCHER))
        assertEquals("com.spotify.music", i.component?.packageName)
        assertEquals("com.spotify.music.Main", i.component?.className)
    }
}
