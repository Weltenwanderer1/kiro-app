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
        assertEquals("Gespräch mit Kiro läuft", talking.title)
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
        assertEquals("Gespräch mit Kiro läuft", pub.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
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
}
