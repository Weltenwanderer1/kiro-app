package app.kiro.actions

import org.junit.Assert.assertEquals
import org.junit.Test

/** The decision table: what the phone does with which type, depending on the screen and the two switches. */
class ActionPolicyTest {
    private val timer = PhoneAction.Timer(60, "")
    private val alarm = PhoneAction.Alarm(7, 0, emptyList(), "")
    private val navigate = PhoneAction.Navigate("Wien", NavMode.Drive)
    private val openApp = PhoneAction.OpenApp("Spotify")
    private val torch = PhoneAction.Torch(true)
    private val media = PhoneAction.Media(MediaCmd.Play)
    private val url = PhoneAction.OpenUrl("https://example.org")
    private val dial = PhoneAction.Dial("112")
    private val sms = PhoneAction.SmsDraft("112", "x")
    private val dnd = PhoneAction.Dnd(true, 5)

    private fun d(a: PhoneAction, visible: Boolean, enabled: Boolean = true, direct: Boolean = true) = ActionPolicy.decide(a, visible, enabled, direct)

    @Test fun `harmless and visible runs now`() {
        for (a in listOf(timer, alarm, navigate, openApp, torch, media)) assertEquals(a.type, ActionDecision.RunNow, d(a, visible = true))
    }

    @Test fun `harmless and away runs from the service only without an activity`() {
        assertEquals(ActionDecision.RunNow, d(torch, visible = false))
        assertEquals(ActionDecision.RunNow, d(media, visible = false))
        for (a in listOf(timer, alarm, navigate, openApp)) assertEquals(a.type, ActionDecision.NotifyRun, d(a, visible = false))
    }

    @Test fun `the four with a yes always ask`() {
        for (a in listOf(url, dial, sms, dnd)) {
            assertEquals(a.type, ActionDecision.AskInApp, d(a, visible = true))
            assertEquals(a.type, ActionDecision.NotifyAsk, d(a, visible = false))
            // and switching "direct" on or off changes nothing for them
            assertEquals(a.type, ActionDecision.AskInApp, d(a, visible = true, direct = false))
        }
    }

    @Test fun `direct off asks for everything`() {
        for (a in listOf(timer, alarm, navigate, openApp, torch, media)) {
            assertEquals(a.type, ActionDecision.AskInApp, d(a, visible = true, direct = false))
            assertEquals(a.type, ActionDecision.NotifyAsk, d(a, visible = false, direct = false))
        }
    }

    @Test fun `actions off ignores everything`() {
        for (a in listOf(timer, alarm, navigate, openApp, torch, media, url, dial, sms, dnd)) {
            assertEquals(a.type, ActionDecision.Ignore, d(a, visible = true, enabled = false))
            assertEquals(a.type, ActionDecision.Ignore, d(a, visible = false, enabled = false, direct = false))
        }
    }
}
