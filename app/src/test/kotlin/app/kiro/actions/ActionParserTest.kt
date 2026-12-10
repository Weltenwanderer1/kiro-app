package app.kiro.actions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The strict reader: the server's real messages in, every deviation out. The limits are those of kiro-phone.py. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActionParserTest {
    private fun valid(text: String): ActionEnvelope = (ActionParser.parse(text) as? ParsedAction.Valid)?.envelope ?: error("not valid: $text")
    private fun action(text: String): PhoneAction = valid(text).action
    private fun invalid(text: String) = assertTrue("should be rejected: $text", ActionParser.parse(text) is ParsedAction.Invalid)
    private fun p(type: String, params: String) = ActionFixtures.make(type, params)

    // ---- the real messages ----

    @Test fun `every message of the server script is read as it says`() {
        assertEquals(PhoneAction.Timer(600, "Nudeln"), action(ActionFixtures.timer))
        assertEquals(PhoneAction.Timer(45, ""), action(ActionFixtures.timerNoLabel))
        assertEquals(PhoneAction.Alarm(6, 30, listOf(Weekday.Mo, Weekday.Di, Weekday.Mi), "Aufstehen"), action(ActionFixtures.alarm))
        assertEquals(PhoneAction.Alarm(7, 5, emptyList(), ""), action(ActionFixtures.alarmOnce))
        assertEquals(PhoneAction.Navigate("Albertgasse 18, 1080 Wien", NavMode.Walk), action(ActionFixtures.navigateWalk))
        assertEquals(PhoneAction.Navigate("Wien", NavMode.Transit), action(ActionFixtures.navigateTransit))
        assertEquals(PhoneAction.OpenApp("Spotify"), action(ActionFixtures.openApp))
        assertEquals(PhoneAction.OpenUrl("https://example.org/a?b=c"), action(ActionFixtures.openUrl))
        assertEquals(PhoneAction.Torch(true), action(ActionFixtures.torchOn))
        assertEquals(PhoneAction.Torch(false), action(ActionFixtures.torchOff))
        assertEquals(PhoneAction.Media(MediaCmd.Pause), action(ActionFixtures.mediaPause))
        assertEquals(PhoneAction.Dial("+43 1 234567"), action(ActionFixtures.dial))
        assertEquals(PhoneAction.SmsDraft("+436641234567", "Hallo Käse"), action(ActionFixtures.smsDraft))
        assertEquals(PhoneAction.Dnd(true, 60), action(ActionFixtures.dndOn60))
        assertEquals(PhoneAction.Dnd(true, null), action(ActionFixtures.dndOnOpen))
        assertEquals(PhoneAction.Dnd(false, null), action(ActionFixtures.dndOff))
    }

    @Test fun `the envelope carries id and the server times`() {
        val e = valid(ActionFixtures.timer)
        assertEquals("94d92853-cd05-46e3-909c-c9163f405a34", e.id)
        assertEquals(ActionFixtures.CREATED, e.created)
        assertEquals(ActionFixtures.EXPIRES, e.expires)
    }

    @Test fun `the live probe of the spec is read`() {
        // as ntfy delivers it: the `message` field of the event, the JSON of the action as a string
        val live = """{"v": 1, "id": "39e1b0f2-5c7e-4c1e-9b7a-0d6f3a8e2c11", "type": "media", "created": 1796481346, "expires": 1796481946, "params": {"cmd": "pause"}}"""
        assertEquals(PhoneAction.Media(MediaCmd.Pause), action(live))
    }

    @Test fun `compact json without spaces is the same`() {
        assertEquals(PhoneAction.Torch(true), action("""{"v":1,"id":"x","type":"torch","created":1,"expires":2,"params":{"on":true}}"""))
    }

    // ---- broken, foreign, unknown ----

    @Test fun `broken input is invalid and never throws`() {
        for (s in listOf("", "   ", "{", "{kaputt", "[]", "null", "42", "\"text\"", "true", "{\"v\":1", "\u0000\u0001", "{\"v\":1,\"id\":\"x\"}", "😀".repeat(1000))) invalid(s)
    }

    @Test fun `any garbage is answered with invalid`() {
        val rnd = java.util.Random(7)
        repeat(300) {
            val s = buildString { repeat(rnd.nextInt(60)) { append("{}[]\":,0123456789truefalsnl vidtypeparams".random(kotlin.random.Random(rnd.nextLong()))) } }
            ActionParser.parse(s) // must not throw
        }
    }

    @Test fun `only version 1 is accepted`() {
        for (v in listOf("2", "0", "-1", "\"1\"", "1.5", "null", "true")) invalid(ActionFixtures.timer.replace("\"v\": 1", "\"v\": $v"))
        invalid(ActionFixtures.timer.replace("\"v\": 1, ", ""))
    }

    @Test fun `an unknown type is invalid`() {
        invalid(p("reboot", "{}"))
        invalid(p("call", """{"number": "112"}"""))
        invalid(p("TIMER", """{"seconds": 5, "label": ""}"""))
        invalid(ActionFixtures.timer.replace("\"type\": \"timer\"", "\"type\": 7"))
    }

    @Test fun `envelope fields are required and typed`() {
        invalid(ActionFixtures.timer.replace("\"id\": \"94d92853-cd05-46e3-909c-c9163f405a34\", ", ""))
        invalid(ActionFixtures.timer.replace("94d92853-cd05-46e3-909c-c9163f405a34", ""))
        invalid(ActionFixtures.timer.replace("94d92853-cd05-46e3-909c-c9163f405a34", "x".repeat(101)))
        invalid(ActionFixtures.timer.replace("\"expires\": ${ActionFixtures.EXPIRES}, ", ""))
        invalid(ActionFixtures.timer.replace("\"expires\": ${ActionFixtures.EXPIRES}", "\"expires\": \"bald\""))
        invalid(ActionFixtures.timer.replace("\"created\": ${ActionFixtures.CREATED}, ", ""))
        invalid(ActionFixtures.timer.replace("\"params\": {\"seconds\": 600, \"label\": \"Nudeln\"}", "\"params\": [1]"))
        invalid(ActionFixtures.timer.replace("\"params\": {\"seconds\": 600, \"label\": \"Nudeln\"}", "\"params\": null"))
    }

    @Test fun `a parameter the server never sends rejects the action`() {
        invalid(p("timer", """{"seconds": 60, "label": "", "package": "evil"}"""))
        invalid(p("open_app", """{"app": "Spotify", "activity": "x.Y"}"""))
        invalid(p("dial", """{"number": "112", "call": true}"""))
        invalid(p("torch", """{"on": true, "extra": 1}"""))
    }

    // ---- limits per type ----

    @Test fun `timer 1 s to 24 h`() {
        for (s in listOf(1, 600, 86_400)) assertEquals(PhoneAction.Timer(s, ""), action(p("timer", """{"seconds": $s, "label": ""}""")))
        for (s in listOf("0", "-5", "86401", "1.5", "\"60\"", "null", "true", "99999999999")) invalid(p("timer", """{"seconds": $s, "label": ""}"""))
        invalid(p("timer", """{"label": "x"}"""))
        invalid(p("timer", """{"seconds": 60, "label": 5}"""))
        assertEquals(PhoneAction.Timer(60, ""), action(p("timer", """{"seconds": 60}"""))) // label is optional
    }

    @Test fun `a long label is shortened not rejected`() {
        val t = action(p("timer", """{"seconds": 60, "label": "${"x".repeat(500)}"}""")) as PhoneAction.Timer
        assertEquals(ActionParser.MAX_LABEL, t.label.length)
    }

    @Test fun `alarm hour 0-23 minute 0-59 days from the fixed list`() {
        assertEquals(PhoneAction.Alarm(0, 0, emptyList(), ""), action(p("alarm", """{"hour": 0, "minute": 0, "days": [], "label": ""}""")))
        assertEquals(PhoneAction.Alarm(23, 59, emptyList(), ""), action(p("alarm", """{"hour": 23, "minute": 59, "days": [], "label": ""}""")))
        assertEquals(
            PhoneAction.Alarm(8, 0, Weekday.entries.toList(), ""),
            action(p("alarm", """{"hour": 8, "minute": 0, "days": ["mo","di","mi","do","fr","sa","so"], "label": ""}""")),
        )
        for ((h, m) in listOf(24 to 0, -1 to 0, 7 to 60, 7 to -1)) invalid(p("alarm", """{"hour": $h, "minute": $m, "days": [], "label": ""}"""))
        invalid(p("alarm", """{"hour": "7", "minute": 0, "days": [], "label": ""}"""))
        invalid(p("alarm", """{"hour": 7, "minute": 0, "days": ["xx"], "label": ""}"""))
        invalid(p("alarm", """{"hour": 7, "minute": 0, "days": ["Mo"], "label": ""}"""))
        invalid(p("alarm", """{"hour": 7, "minute": 0, "days": ["mo","mo"], "label": ""}"""))
        invalid(p("alarm", """{"hour": 7, "minute": 0, "days": "mo", "label": ""}"""))
        invalid(p("alarm", """{"hour": 7, "minute": 0, "days": [1], "label": ""}"""))
    }

    @Test fun `navigate target up to 300 characters and one of four modes`() {
        for (m in listOf("drive", "walk", "transit", "bike")) assertEquals(NavMode.of(m), (action(p("navigate", """{"to": "Wien", "mode": "$m"}""")) as PhoneAction.Navigate).mode)
        assertEquals(300, (action(p("navigate", """{"to": "${"a".repeat(300)}", "mode": "drive"}""")) as PhoneAction.Navigate).to.length)
        invalid(p("navigate", """{"to": "${"a".repeat(301)}", "mode": "drive"}"""))
        invalid(p("navigate", """{"to": "", "mode": "drive"}"""))
        invalid(p("navigate", """{"to": "   ", "mode": "drive"}"""))
        invalid(p("navigate", """{"mode": "drive"}"""))
        invalid(p("navigate", """{"to": "Wien", "mode": "fly"}"""))
        invalid(p("navigate", """{"to": "Wien", "mode": 1}"""))
        assertEquals(NavMode.Drive, (action(p("navigate", """{"to": "Wien"}""")) as PhoneAction.Navigate).mode)
    }

    @Test fun `open_app name up to 100 characters`() {
        assertEquals(PhoneAction.OpenApp("a".repeat(100)), action(p("open_app", """{"app": "${"a".repeat(100)}"}""")))
        invalid(p("open_app", """{"app": "${"a".repeat(101)}"}"""))
        invalid(p("open_app", """{"app": ""}"""))
        invalid(p("open_app", """{"app": 5}"""))
        invalid(p("open_app", """{}"""))
    }

    @Test fun `open_url only http and https up to 2000 characters`() {
        val long = "https://example.org/" + "a".repeat(2000 - "https://example.org/".length)
        assertEquals(2000, long.length)
        assertEquals(PhoneAction.OpenUrl(long), action(p("open_url", """{"url": "$long"}""")))
        invalid(p("open_url", """{"url": "${long}a"}"""))
        assertEquals(PhoneAction.OpenUrl("http://10.0.0.1:8080/x"), action(p("open_url", """{"url": "http://10.0.0.1:8080/x"}""")))
        for (u in listOf("ftp://example.org", "javascript:alert(1)", "file:///etc/passwd", "intent://x#Intent;end", "content://x", "tel:112", "example.org", "https://", "http://", "HTTPS://example.org", "")) {
            invalid(p("open_url", """{"url": "$u"}"""))
        }
        invalid(p("open_url", """{"url": 5}"""))
    }

    @Test fun `torch needs a real boolean`() {
        for (v in listOf("\"true\"", "1", "null", "\"on\"")) invalid(p("torch", """{"on": $v}"""))
        invalid(p("torch", "{}"))
    }

    @Test fun `media takes the four commands only`() {
        for (c in listOf("play", "pause", "next", "prev")) assertEquals(MediaCmd.of(c), (action(p("media", """{"cmd": "$c"}""")) as PhoneAction.Media).cmd)
        for (c in listOf("stop", "previous", "Play", "", "volume_up")) invalid(p("media", """{"cmd": "$c"}"""))
        invalid(p("media", "{}"))
    }

    @Test fun `dial number is the scripts pattern`() {
        for (n in listOf("+43 1 234567", "112", "0043(1)234/567-8", "+436641234567", "1".repeat(30))) assertEquals(PhoneAction.Dial(n), action(p("dial", """{"number": "$n"}""")))
        for (n in listOf("12", "", "abc", "+43 1 23a", "1".repeat(31), "*#06#", "112;rm", "+43 1\\n234", "tel:112", "++43123")) invalid(p("dial", """{"number": "$n"}"""))
        invalid(p("dial", """{"number": 112}"""))
    }

    @Test fun `sms draft needs a number and text up to 1000 characters`() {
        assertEquals(PhoneAction.SmsDraft("+436641234567", "x".repeat(1000)), action(p("sms_draft", """{"to": "+436641234567", "text": "${"x".repeat(1000)}"}""")))
        invalid(p("sms_draft", """{"to": "+436641234567", "text": "${"x".repeat(1001)}"}"""))
        invalid(p("sms_draft", """{"to": "+436641234567", "text": ""}"""))
        invalid(p("sms_draft", """{"to": "mama", "text": "Hi"}"""))
        invalid(p("sms_draft", """{"to": "+436641234567"}"""))
        invalid(p("sms_draft", """{"text": "Hi"}"""))
    }

    @Test fun `dnd minutes 1 to 1440 and only together with on`() {
        for (m in listOf(1, 60, 1440)) assertEquals(PhoneAction.Dnd(true, m), action(p("dnd", """{"on": true, "minutes": $m}""")))
        for (m in listOf("0", "-1", "1441", "1.5", "\"60\"", "true")) invalid(p("dnd", """{"on": true, "minutes": $m}"""))
        invalid(p("dnd", """{"on": false, "minutes": 30}"""))
        invalid(p("dnd", """{"minutes": 30}"""))
        invalid(p("dnd", """{"on": "true"}"""))
        assertEquals(PhoneAction.Dnd(true, null), action(p("dnd", """{"on": true}""")))
        assertEquals(PhoneAction.Dnd(false, null), action(p("dnd", """{"on": false}""")))
    }

    @Test fun `the tier of each type`() {
        val ask = listOf(ActionFixtures.openUrl, ActionFixtures.dial, ActionFixtures.smsDraft, ActionFixtures.dndOn60, ActionFixtures.dndOnOpen, ActionFixtures.dndOff)
        val direct = ActionFixtures.all - ask.toSet()
        for (m in ask) assertTrue(m, action(m).needsConfirmation)
        for (m in direct) assertTrue(m, !action(m).needsConfirmation)
    }
}
