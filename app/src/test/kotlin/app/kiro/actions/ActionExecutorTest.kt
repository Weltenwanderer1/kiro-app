package app.kiro.actions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActionExecutorTest {
    private val phone = FakePhone()
    private val ex = ActionExecutor(phone)

    @Test fun `done lines name what was done`() {
        assertEquals(ActionOutcome.Done("⏱ Timer 10 min „Nudeln“ gestellt"), ex.execute(PhoneAction.Timer(600, "Nudeln")))
        assertEquals(ActionOutcome.Done("⏰ Wecker 06:30 (Mo, Di, Mi) „Aufstehen“ gestellt"), ex.execute(PhoneAction.Alarm(6, 30, listOf(Weekday.Mo, Weekday.Di, Weekday.Mi), "Aufstehen")))
        assertEquals(ActionOutcome.Done("🔦 Taschenlampe an"), ex.execute(PhoneAction.Torch(true)))
        assertEquals(ActionOutcome.Done("⏯ Wiedergabe: Pause"), ex.execute(PhoneAction.Media(MediaCmd.Pause)))
        assertEquals(ActionOutcome.Done("🧭 Navigation nach Wien gestartet"), ex.execute(PhoneAction.Navigate("Wien", NavMode.Walk)))
        assertEquals(ActionOutcome.Done("App „Spotify“ geöffnet"), ex.execute(PhoneAction.OpenApp("spotify")))
    }

    @Test fun `durations read naturally`() {
        assertEquals("45 s", ActionText.duration(45))
        assertEquals("1 min", ActionText.duration(60))
        assertEquals("1 h 30 min", ActionText.duration(5400))
        assertEquals("24 h", ActionText.duration(86400))
        assertEquals("1 h 1 s", ActionText.duration(3601))
    }

    @Test fun `failures say what is missing`() {
        phone.canStart = false
        assertEquals("Keine Uhr-App gefunden", (ex.execute(PhoneAction.Timer(60, "")) as ActionOutcome.Failed).text)
        assertEquals("Keine Karten-App gefunden", (ex.execute(PhoneAction.Navigate("x", NavMode.Drive)) as ActionOutcome.Failed).text)
        assertEquals("Kein Browser gefunden", (ex.execute(PhoneAction.OpenUrl("https://a.b")) as ActionOutcome.Failed).text)
        assertEquals("Keine Telefon-App gefunden", (ex.execute(PhoneAction.Dial("112")) as ActionOutcome.Failed).text)
        assertEquals("Keine Nachrichten-App gefunden", (ex.execute(PhoneAction.SmsDraft("112", "x")) as ActionOutcome.Failed).text)
    }

    @Test fun `ambiguous and unknown apps start nothing`() {
        phone.apps = listOf(LauncherApp("Kamera", "a", "a.A"), LauncherApp("Kamera", "b", "b.B"))
        assertEquals("App „Kamera“ ist nicht eindeutig", (ex.execute(PhoneAction.OpenApp("Kamera")) as ActionOutcome.Failed).text)
        assertEquals("App „Foo“ nicht gefunden", (ex.execute(PhoneAction.OpenApp("Foo")) as ActionOutcome.Failed).text)
        assertTrue(phone.started.isEmpty())
    }

    @Test fun `dnd needs the access first and never switches without it`() {
        phone.dndAccess = false
        assertEquals(ActionOutcome.NeedsDndAccess, ex.execute(PhoneAction.Dnd(true, 30)))
        assertTrue(phone.dnd.isEmpty())
    }

    @Test fun `a thrown exception is a failure`() {
        phone.boom = true
        assertTrue(ex.execute(PhoneAction.Timer(60, "")) is ActionOutcome.Failed)
    }

    @Test fun `long texts are cut in what is shown`() {
        val long = "x".repeat(1000)
        assertTrue(ActionText.ask(PhoneAction.Navigate(long, NavMode.Drive)).length < 400)
        assertTrue(ActionText.ask(PhoneAction.OpenUrl("https://a.b/" + long)).length < 400)
    }

    @Test fun `the question for a url and an sms shows the whole thing the user agrees to`() {
        assertEquals("Diesen Link im Browser öffnen:\nhttps://example.org/a?b=c", ActionText.ask(PhoneAction.OpenUrl("https://example.org/a?b=c")))
        assertEquals("SMS-Entwurf an +436641234567 öffnen (es wird nichts gesendet):\n„Hallo Käse“", ActionText.ask(PhoneAction.SmsDraft("+436641234567", "Hallo Käse")))
        assertEquals("„Nicht stören“ einschalten für 1 h", ActionText.ask(PhoneAction.Dnd(true, 60)))
        assertEquals("„Nicht stören“ ausschalten", ActionText.ask(PhoneAction.Dnd(false, null)))
    }

    @Test fun `the inbox summary of a url shows only the host and an sms shows no text`() {
        assertEquals("Link öffnen: example.org", ActionText.summary(PhoneAction.OpenUrl("https://example.org/geheim?token=1")))
        assertEquals("SMS-Entwurf an +436641234567", ActionText.summary(PhoneAction.SmsDraft("+436641234567", "Privat")))
    }
}
