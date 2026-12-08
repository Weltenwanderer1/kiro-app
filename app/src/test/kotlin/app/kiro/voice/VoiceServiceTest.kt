package app.kiro.voice

import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.Settings
import app.kiro.wake.WakeMode
import app.kiro.wake.WakeState
import app.kiro.wake.WakeThreshold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceServiceTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun `the notification texts and buttons`() {
        val talking = VoiceNoticeModel.of(talking = true, wake = WakeState.LISTENING)!!
        assertEquals("Kiro startet …", talking.title)
        assertEquals(listOf(ServiceAction.END), talking.actions)
        val listening = VoiceNoticeModel.of(false, WakeState.LISTENING)!!
        assertEquals("Kiro hört auf „Hey Kiro“", listening.title)
        assertEquals(listOf("Pause", "Aus"), listening.actions.map { it.label })
        assertEquals(listOf("Weiter", "Aus"), VoiceNoticeModel.of(false, WakeState.PAUSED)!!.actions.map { it.label })
        assertNull("nothing to keep alive", VoiceNoticeModel.of(false, WakeState.OFF))
        assertNull(VoiceNoticeModel.of(false, WakeState.CONVERSATION))
    }

    @Test fun `on the lock screen the conversation notification shows only its headline`() {
        val n = VoiceNotifications.service(ctx, VoiceNoticeModel.of(true, WakeState.LISTENING)!!)
        assertEquals(androidx.core.app.NotificationCompat.VISIBILITY_PRIVATE, n.visibility)
        val pub = n.publicVersion
        assertEquals("Kiro startet …", pub.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertNull(pub.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
        assertEquals(1, n.actions.size)
        assertEquals("Beenden", n.actions[0].title.toString())
        assertTrue(n.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
    }

    @Test fun `the problem notice shows no detail on the lock screen`() {
        val n = VoiceNotifications.problem(ctx, "Das Mikrofon ist belegt")
        assertEquals(androidx.core.app.NotificationCompat.VISIBILITY_PRIVATE, n.visibility)
        assertNull(n.publicVersion.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
    }

    @Test fun `the unlock hint is the one fixed sentence`() {
        val n = VoiceNotifications.unlockHint(ctx)
        assertEquals("Entsperren, um mit Kiro zu reden", n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertNull(n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
    }

    @Test fun `the service is declared as microphone type, not exported`() {
        val info = ctx.packageManager.getServiceInfo(android.content.ComponentName(ctx, VoiceService::class.java), PackageManager.GET_META_DATA)
        assertFalse(info.exported)
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, info.foregroundServiceType)
    }

    @Test fun `the new permissions are exactly the microphone service type and the wake lock, still nothing dangerous`() {
        val req = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
        assertTrue("android.permission.FOREGROUND_SERVICE_MICROPHONE" in req)
        assertTrue("android.permission.WAKE_LOCK" in req)
        for (p in listOf("android.permission.SYSTEM_ALERT_WINDOW", "android.permission.CALL_PHONE", "android.permission.SEND_SMS", "android.permission.ACCESS_FINE_LOCATION", "android.permission.READ_CONTACTS", "android.permission.CAMERA", "android.permission.BIND_ACCESSIBILITY_SERVICE")) assertFalse(p, p in req)
    }

    @Test fun `Hey Kiro is off by default and the stored settings survive`() {
        val s = Settings(ctx)
        assertFalse(s.wakeEnabled)
        assertEquals(WakeMode.CHARGING, s.wakeMode)
        assertFalse(s.wakeWhenLocked)
        assertEquals(WakeThreshold.MEDIUM, s.wakeThreshold)
        assertEquals(0, s.wakeFalseStarts)
        s.wakeEnabled = true; s.wakeMode = WakeMode.ALWAYS; s.wakeWhenLocked = true; s.wakeThreshold = WakeThreshold.HIGH; s.wakeFalseStarts = 3
        val again = Settings(ctx)
        assertTrue(again.wakeEnabled); assertEquals(WakeMode.ALWAYS, again.wakeMode); assertTrue(again.wakeWhenLocked)
        assertEquals(WakeThreshold.HIGH, again.wakeThreshold); assertEquals(3, again.wakeFalseStarts)
    }

    @Test fun `the voice wake lock is not reference counted - one release frees it however often it was renewed`() {
        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
        val wl = newVoiceWakeLock(pm)
        wl.acquire(60_000); wl.acquire(60_000); wl.acquire(60_000) // the renew loop acquires again and again
        assertTrue(wl.isHeld)
        wl.release()
        assertFalse("a counted lock would still be held here (battery)", wl.isHeld)
        // and once more after a new conversation
        wl.acquire(60_000); assertTrue(wl.isHeld); wl.release(); assertFalse(wl.isHeld)
    }

    @Test fun `the licence texts ship in the APK and name every third-party part`() {
        val text = ctx.assets.open("licenses/THIRD_PARTY.txt").bufferedReader().use { it.readText() }
        for (needle in listOf("sherpa-onnx", "ONNX Runtime", "Microsoft Corporation", "MIT License", "Apache License", "Version 2.0, January 2004", "zipformer-gigaspeech", "TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION"))
            assertTrue(needle, needle in text)
    }

    @Test fun `spoken restart variants are recognised after normalizing, ordinary sentences are not`() {
        for (s in listOf("/restart", "  /restart", "slash restart", "Slash Restart!", "Neustart", "mach einen Neustart", "Restart", "gateway neu starten", "Gateway neu starten.", "starte das Gateway neu", "Starte den Server neu", "bitte kiro neu starten", "Kiro, NEUSTART jetzt"))
            assertTrue(s, SpokenRestart.matches(s))
        for (s in listOf("", "wie spät ist es", "starte einen Timer für zehn Minuten", "erzähl mir etwas Neues", "ich fange neu an", "was gibt es im Gateway für Dienste"))
            assertFalse(s, SpokenRestart.matches(s))
    }

    @Test fun `a restart-like spoken line is refused while locked (phone or app) in every spelling, sent when unlocked`() {
        var locked = true
        val sent = mutableListOf<String>()
        val inner = object : VoiceChat {
            override val state = kotlinx.coroutines.flow.MutableStateFlow(app.kiro.protocol.ChatScreenState())
            override suspend fun sendVoice(text: String, interrupted: Boolean): Boolean { sent += text; return true }
            override suspend fun interrupt() {}
        }
        val guard = LockGuardedChat(inner) { locked }
        kotlinx.coroutines.runBlocking {
            for (s in listOf("Neustart", "restart", "slash restart", "Gateway neu starten", "/restart")) assertFalse(s, guard.sendVoice(s, false))
            assertTrue(sent.isEmpty())
            assertTrue(guard.sendVoice("wie spät ist es", false))
            locked = false
            assertTrue(guard.sendVoice("Neustart", false))
        }
        assertEquals(listOf("wie spät ist es", "Neustart"), sent)
    }

    @Test fun `a spoken slash command is refused while the phone is locked, and sent when it is not`() {
        var locked = true
        val sent = mutableListOf<String>()
        val inner = object : VoiceChat {
            override val state = kotlinx.coroutines.flow.MutableStateFlow(app.kiro.protocol.ChatScreenState())
            override suspend fun sendVoice(text: String, interrupted: Boolean): Boolean { sent += text; return true }
            override suspend fun interrupt() {}
        }
        // The wrapper's logic is the same for any VoiceChat: refuse "/..." while locked.
        val guard = LockGuardedChat(inner) { locked }
        kotlinx.coroutines.runBlocking {
            assertFalse(guard.sendVoice("/restart", false))
            assertTrue(guard.sendVoice("wie spät ist es", false))
            locked = false
            assertTrue(guard.sendVoice("/restart", false))
        }
        assertEquals(listOf("wie spät ist es", "/restart"), sent)
    }

    // ---- 0.9.9: the status of "Hey Kiro" as a pop-up ----------------------------------------------------------------------------

    @Test fun `the status text follows the phase with fixed sentences only`() {
        val expected = mapOf(
            Phase.IDLE to "Kiro startet …", Phase.LISTENING to "Kiro hört zu – sprich jetzt", Phase.THINKING to "Kiro denkt nach …",
            Phase.SPEAKING to "Kiro spricht …", Phase.PAUSED to "Gespräch pausiert", Phase.ENDED to "Live-Gespräch beendet",
        )
        assertEquals(Phase.entries.toSet(), expected.keys)
        for ((phase, text) in expected) {
            val n = VoiceNoticeModel.of(talking = true, wake = WakeState.CONVERSATION, phase = phase)!!
            assertEquals(text, n.title)
            assertEquals("the Beenden button stays", listOf(ServiceAction.END), n.actions)
        }
    }

    private fun full(tracker: LiveStatusTracker, visible: Boolean, phases: List<Phase>) =
        phases.map { tracker.update(talking = true, wake = WakeState.CONVERSATION, phase = it, appVisible = visible)!! }

    private val round = listOf(Phase.IDLE, Phase.LISTENING, Phase.THINKING, Phase.SPEAKING, Phase.LISTENING, Phase.THINKING, Phase.SPEAKING, Phase.PAUSED, Phase.LISTENING)

    @Test fun `the pop-up comes exactly once per start and the phases only update the line`() {
        val t = LiveStatusTracker()
        t.update(talking = false, wake = WakeState.LISTENING, phase = Phase.IDLE, appVisible = false) // the quiet "Hey Kiro hört" line is there
        val lines = full(t, visible = false, phases = round)
        assertTrue("every line of this start asks for the pop-up channel", lines.all { it.notice.headsUp })
        assertEquals("one new notification = one pop-up", 1, lines.count { it.fresh })
        assertTrue("and it is the first one, before the microphone is open", lines.first().fresh)
        assertEquals(1, lines.map { it.id }.toSet().size)
        assertEquals(VoiceNotifications.LIVE_ID, lines.first().id)
        // the next start pops up once more
        val back = t.update(talking = false, wake = WakeState.LISTENING, phase = Phase.IDLE, appVisible = false)!!
        assertFalse(back.notice.headsUp); assertEquals(VoiceNotifications.SERVICE_ID, back.id); assertTrue(back.fresh)
        assertEquals(1, full(t, visible = false, phases = round).count { it.fresh })
    }

    @Test fun `no pop-up when the app is on screen`() {
        val t = LiveStatusTracker()
        t.update(talking = false, wake = WakeState.LISTENING, phase = Phase.IDLE, appVisible = true)
        val lines = full(t, visible = true, phases = round)
        assertTrue(lines.none { it.notice.headsUp })
        assertTrue("the quiet line is only updated, never replaced", lines.none { it.fresh })
        assertTrue(lines.all { it.id == VoiceNotifications.SERVICE_ID })
    }

    @Test fun `the decision is made at the start, leaving the app later does not make it pop up`() {
        val t = LiveStatusTracker()
        val a = t.update(talking = true, wake = WakeState.CONVERSATION, phase = Phase.IDLE, appVisible = true)!!
        val b = t.update(talking = true, wake = WakeState.CONVERSATION, phase = Phase.LISTENING, appVisible = false)!!
        assertFalse(a.notice.headsUp); assertFalse(b.notice.headsUp); assertFalse(b.fresh)
    }

    @Test fun `nothing to keep alive means no line`() {
        assertNull(LiveStatusTracker().update(talking = false, wake = WakeState.OFF, phase = Phase.IDLE, appVisible = false))
    }

    @Test fun `the pop-up channel is high, silent and the line shows nothing but its fixed sentence on the lock screen`() {
        VoiceChannels.create(ctx)
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        val ch = nm.getNotificationChannel(VoiceChannels.LIVE)!!
        assertEquals(android.app.NotificationManager.IMPORTANCE_HIGH, ch.importance)
        assertNull(ch.sound); assertFalse(ch.shouldVibrate())
        assertEquals("the permanent line stays quiet", android.app.NotificationManager.IMPORTANCE_LOW, nm.getNotificationChannel(VoiceChannels.SERVICE)!!.importance)
        val notice = VoiceNoticeModel.of(true, WakeState.CONVERSATION, Phase.LISTENING, headsUp = true)!!
        val n = VoiceNotifications.service(ctx, notice)
        assertEquals(VoiceChannels.LIVE, n.channelId)
        assertEquals("Kiro hört zu – sprich jetzt", n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertNull("never any content", n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
        assertEquals(androidx.core.app.NotificationCompat.VISIBILITY_PRIVATE, n.visibility)
        assertNull(n.publicVersion.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
        assertEquals(listOf("Beenden"), n.actions.map { it.title.toString() })
        assertTrue(n.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
        // 0.9.9 had setSilent(true) here: androidx then groups it as "silent" with GROUP_ALERT_SUMMARY and the pop-up never shows.
        assertNull("the pop-up must not sit in a group, a group child never pops up", n.group)
        assertEquals(android.app.Notification.GROUP_ALERT_ALL, n.groupAlertBehavior)
        assertEquals(VoiceChannels.SERVICE, VoiceNotifications.service(ctx, notice.copy(headsUp = false)).channelId)
    }

    @Test fun `the ended line is a fixed sentence that disappears by itself after four seconds`() {
        val n = VoiceNotifications.ended(ctx)
        assertEquals("Live-Gespräch beendet", n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertNull(n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
        assertEquals(4_000L, n.timeoutAfter)
        assertEquals("a quiet channel: no second pop-up", VoiceChannels.HINT, n.channelId)
    }
}
