package app.kiro.voice

import android.content.Intent
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The rule for the assistant key and the headset: the same as "Hey Kiro" without "Auch bei gesperrtem Handy". */
class AssistPolicyTest {
    @Test fun `unlocked phone and unlocked app talk`() = assertEquals(AssistAction.TALK, AssistPolicy.decide(phoneLocked = false, appNeedsUnlock = false))
    @Test fun `locked phone only unlocks`() = assertEquals(AssistAction.UNLOCK_ONLY, AssistPolicy.decide(phoneLocked = true, appNeedsUnlock = false))
    @Test fun `app lock only unlocks`() = assertEquals(AssistAction.UNLOCK_ONLY, AssistPolicy.decide(phoneLocked = false, appNeedsUnlock = true))
    @Test fun `both locked only unlocks`() = assertEquals(AssistAction.UNLOCK_ONLY, AssistPolicy.decide(phoneLocked = true, appNeedsUnlock = true))
}

@RunWith(RobolectricTestRunner::class)
class AssistIntentTest {
    @Test fun `assist and voice command are the two entries`() {
        assertTrue(AssistIntent.isAssist(Intent(Intent.ACTION_ASSIST)))
        assertTrue(AssistIntent.isAssist(Intent(Intent.ACTION_VOICE_COMMAND)))
        assertFalse(AssistIntent.isAssist(Intent(Intent.ACTION_MAIN)))
        assertFalse(AssistIntent.isAssist(Intent(Intent.ACTION_VIEW)))
        assertFalse(AssistIntent.isAssist(Intent(TalkIntent.ACTION)))
        assertFalse(AssistIntent.isAssist(null))
    }

    @Test fun `an assistant intent is not the talk intent - the lock rule applies only to it`() {
        assertFalse(TalkIntent.isTalk(Intent(Intent.ACTION_ASSIST)))
        assertFalse(TalkIntent.isTalk(Intent(Intent.ACTION_VOICE_COMMAND)))
    }

    @Test fun `the manifest offers the two actions on the main activity`() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        for (action in listOf(Intent.ACTION_ASSIST, Intent.ACTION_VOICE_COMMAND)) {
            val r = ctx.packageManager.queryIntentActivities(Intent(action).addCategory(Intent.CATEGORY_DEFAULT).setPackage(ctx.packageName), 0)
            assertEquals("$action resolves to exactly one activity", 1, r.size)
            assertEquals("app.kiro.MainActivity", r.single().activityInfo.name)
        }
    }

    @Test fun `nothing is shown over the lock screen and no new permission came with it`() {
        val text = java.io.File("src/main/AndroidManifest.xml").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        assertFalse("no showWhenLocked", text.contains("showWhenLocked"))
        assertFalse("no turnScreenOn", text.contains("turnScreenOn"))
        assertFalse("no VoiceInteractionService needed", text.contains("VoiceInteractionService") || text.contains("BIND_VOICE_INTERACTION"))
        val perms = Regex("<uses-permission[^>]*android:name=\"([^\"]+)\"").findAll(text).map { it.groupValues[1] }.toSet()
        // The list of 0.6.0 (docs/SPEC-0.7: "keine neuen uses-permission"); the built APK is compared with aapt2 as well.
        // 0.9.4 adds exactly one: SCHEDULE_EXACT_ALARM, so "Senden planen" can go out on the minute (docs/SPEC-0.9.4.md).
        // 0.16 adds UPDATE_PACKAGES_WITHOUT_USER_ACTION for the app updater, not for Assist.
        assertEquals(
            setOf(
                "android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE", "android.permission.USE_BIOMETRIC",
                "android.permission.REQUEST_INSTALL_PACKAGES", "android.permission.RECORD_AUDIO", "android.permission.POST_NOTIFICATIONS",
                "android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING",
                "android.permission.RECEIVE_BOOT_COMPLETED", "com.android.alarm.permission.SET_ALARM",
                "android.permission.ACCESS_NOTIFICATION_POLICY", "android.permission.FOREGROUND_SERVICE_MICROPHONE", "android.permission.WAKE_LOCK",
                "android.permission.SCHEDULE_EXACT_ALARM",
                "android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION",
            ),
            perms,
        )
    }

    @Test fun `the settings page list ends at the app info, so a button always leads somewhere`() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val list = AssistIntent.settingsIntents(ctx)
        assertEquals(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS, list.first().action)
        assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, list.last().action)
        assertNull(list.first().data)
    }
}

class HeadsetKeysTest {
    @Test fun `a fresh press of the headset button counts, a held key and the release do not`() {
        assertTrue(HeadsetKeys.isPress(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_DOWN, 0))
        assertTrue(HeadsetKeys.isPress(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN, 0))
        assertFalse("release", HeadsetKeys.isPress(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_UP, 0))
        assertFalse("held", HeadsetKeys.isPress(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_DOWN, 1))
    }

    @Test fun `only the play buttons are ours - volume, next and previous stay with the system`() {
        for (k in listOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_A)) {
            assertFalse(k.toString(), HeadsetKeys.isOurs(k))
            assertFalse(HeadsetKeys.isPress(k, KeyEvent.ACTION_DOWN, 0))
        }
        assertTrue(HeadsetKeys.isOurs(KeyEvent.KEYCODE_HEADSETHOOK))
    }
}
