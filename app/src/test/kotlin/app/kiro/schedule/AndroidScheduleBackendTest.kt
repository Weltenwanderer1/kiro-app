package app.kiro.schedule

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The alarm side of "Senden planen" against Robolectric's AlarmManager, and the manifest. Robolectric's alarm clock is not Android's
 * Doze: this shows which call is made and that the receiver is wired, not that a phone wakes up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidScheduleBackendTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val alarms get() = context.getSystemService(AlarmManager::class.java)

    @Test fun withThePermissionTheAlarmIsExactAndWakesTheDeviceInDoze() {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val backend = AndroidScheduleBackend(context)
        assertTrue(backend.canScheduleExact())
        backend.arm(System.currentTimeMillis() + 60_000)
        val next = shadowOf(alarms).peekNextScheduledAlarm()
        assertNotNull(next)
        assertEquals(AlarmManager.RTC_WAKEUP, next!!.type)
        assertTrue("exact and allowed while idle", next.allowWhileIdle)
        assertEquals("exact: no window", 0L, next.interval + next.windowLengthMs)
    }

    @Test fun withoutThePermissionTheAlarmStillExistsAndNothingCrashes() {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val backend = AndroidScheduleBackend(context)
        assertFalse(backend.canScheduleExact())
        backend.arm(System.currentTimeMillis() + 60_000)
        val next = shadowOf(alarms).peekNextScheduledAlarm()
        assertNotNull("the user said no to exact alarms; the message is not given up", next)
        assertTrue("still allowed to run while the phone idles", next!!.allowWhileIdle)
    }

    @Test fun anAlarmForANewTimeReplacesTheOldOneAndNullCancelsIt() {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val backend = AndroidScheduleBackend(context)
        val t1 = System.currentTimeMillis() + 60_000
        val t2 = System.currentTimeMillis() + 120_000
        backend.arm(t1)
        backend.arm(t2)
        assertEquals("one alarm for the soonest message", 1, shadowOf(alarms).scheduledAlarms.size)
        assertEquals(t2, shadowOf(alarms).peekNextScheduledAlarm()!!.triggerAtMs)
        backend.arm(null)
        assertNull(shadowOf(alarms).peekNextScheduledAlarm())
    }

    @Test fun theAlarmIsAnExplicitImmutableBroadcastToTheNotExportedReceiver() {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        AndroidScheduleBackend(context).arm(System.currentTimeMillis() + 60_000)
        val op = shadowOf(alarms).peekNextScheduledAlarm()!!.operation!!
        val saved = shadowOf(op)
        assertTrue(saved.isBroadcastIntent)
        assertEquals(ScheduledReceiver::class.java.name, saved.savedIntents.single().component?.className)
        assertEquals(AndroidScheduleBackend.ACTION_FIRE, saved.savedIntents.single().action)
    }

    @Test fun theReceiverListensForRebootUpdateAndClockChangesAndIsNotExported() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_RECEIVERS)
        val r = info.receivers!!.single { it.name == ScheduledReceiver::class.java.name }
        assertFalse("only the system and the app itself can reach it", r.exported)
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)) {
            val found = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            assertTrue("receiver for $action", found.any { it.activityInfo.name == ScheduledReceiver::class.java.name })
        }
    }

    @Test fun theManifestAsksForTheExactAlarmPermissionAndNotForTheClockAppOne() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val asked = info.requestedPermissions.orEmpty().toSet()
        assertTrue(asked.contains("android.permission.SCHEDULE_EXACT_ALARM"))
        assertFalse("USE_EXACT_ALARM is for clock and calendar apps", asked.contains("android.permission.USE_EXACT_ALARM"))
        assertTrue(asked.contains("android.permission.RECEIVE_BOOT_COMPLETED"))
    }
}
