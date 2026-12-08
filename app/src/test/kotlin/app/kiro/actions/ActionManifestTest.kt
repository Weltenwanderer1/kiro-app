package app.kiro.actions

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The permissions of the app: what 0.4 needs, and the dangerous ones it must never ask for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActionManifestTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val pm get() = ctx.packageManager
    private val requested: Set<String> get() =
        pm.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()

    @Test fun `the two permissions of the actions are there`() {
        assertTrue("com.android.alarm.permission.SET_ALARM" in requested)
        assertTrue("android.permission.ACCESS_NOTIFICATION_POLICY" in requested)
    }

    @Test fun `the exact alarm permission came with the schedule of 0_9_4`() {
        assertTrue("android.permission.SCHEDULE_EXACT_ALARM" in requested)
    }

    @Test fun `no permission that could call, text, find, watch or draw over`() {
        val never = listOf(
            "android.permission.CALL_PHONE", "android.permission.CALL_PRIVILEGED", "android.permission.SEND_SMS", "android.permission.READ_SMS",
            "android.permission.RECEIVE_SMS", "android.permission.READ_CONTACTS", "android.permission.WRITE_CONTACTS",
            "android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_BACKGROUND_LOCATION",
            "android.permission.SYSTEM_ALERT_WINDOW", "android.permission.BIND_ACCESSIBILITY_SERVICE", "android.permission.CAMERA",
            "android.permission.READ_PHONE_STATE", "android.permission.READ_CALL_LOG", "android.permission.QUERY_ALL_PACKAGES",
            // SCHEDULE_EXACT_ALARM came with 0.9.4 ("Senden planen", docs/SPEC-0.9.4.md); USE_EXACT_ALARM (clock apps) stays out.
            "android.permission.USE_EXACT_ALARM", "android.permission.WRITE_SETTINGS",
            "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", "android.permission.MODIFY_AUDIO_SETTINGS",
        )
        for (p in never) assertFalse("$p must not be requested", p in requested)
    }

    @Test fun `no accessibility service and no notification listener is declared`() {
        val services = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SERVICES).services.orEmpty()
        assertTrue(services.none { it.permission == "android.permission.BIND_ACCESSIBILITY_SERVICE" })
        assertTrue(services.none { it.permission == "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" })
    }

    @Test fun `the activity and the receiver of the actions are not exported`() {
        val activity = pm.getActivityInfo(ComponentName(ctx, ActionActivity::class.java), 0)
        assertFalse(activity.exported)
        assertTrue(activity.flags and android.content.pm.ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        val receiver = pm.getReceiverInfo(ComponentName(ctx, ActionReceiver::class.java), 0)
        assertFalse(receiver.exported)
        assertEquals(ctx.packageName, receiver.packageName)
    }
}
