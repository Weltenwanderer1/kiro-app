package app.kiro.push

import android.app.Application
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import app.kiro.AppContainer
import app.kiro.AuthState
import app.kiro.KiroApplication
import app.kiro.as0912Owner
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The foreground service and the boot receiver, started the way Android starts them. The phone has no Tailscale here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PushServiceTest {
    private val app: KiroApplication = ApplicationProvider.getApplicationContext()
    private val container get() = app.container

    /** The container is signed out in a fresh test process; push only runs with an account. */
    @Suppress("UNCHECKED_CAST")
    private fun signedIn(on: Boolean) {
        val f = AppContainer::class.java.getDeclaredField("_auth").apply { isAccessible = true }
        (f.get(container) as kotlinx.coroutines.flow.MutableStateFlow<AuthState>).value =
            if (on) AuthState.SignedIn else AuthState.SignedOut()
    }

    @Before fun signIn() {
        container.settings.as0912Owner().serverUrl = "http://100.64.0.1:9120" // an owner who updated: push on, the old port and topics, the old server on the Tailscale range (a fresh 0.10 install has neither)
        signedIn(true)
    }

    @After fun stopStream() = container.push.stop()

    private fun service() = Robolectric.buildService(PushService::class.java, Intent(app, PushService::class.java))

    @Test fun `the service goes to the foreground as remoteMessaging with the quiet status notification`() {
        val c = service().create()
        c.startCommand(0, 1)
        val shadow = shadowOf(c.get())
        val n = shadow.lastForegroundNotification
        assertNotNull(n)
        assertEquals(PushChannels.STATUS, n.channelId)
        assertEquals(NotificationFactory.STATUS_ID, shadow.lastForegroundNotificationId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING, c.get().foregroundServiceType)
        c.destroy()
    }

    @Test fun `the manifest declares the service with the right type and the permissions`() {
        val pm = app.packageManager
        val info = pm.getServiceInfo(android.content.ComponentName(app, PushService::class.java), android.content.pm.PackageManager.GET_META_DATA)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING, info.foregroundServiceType)
        assertTrue(!info.exported)
        val perms = pm.getPackageInfo(app.packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
        for (p in listOf(
            "android.permission.POST_NOTIFICATIONS", "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING", "android.permission.RECEIVE_BOOT_COMPLETED",
        )) assertTrue("missing $p", p in perms)
        assertTrue("dataSync must not be used", "android.permission.FOREGROUND_SERVICE_DATA_SYNC" !in perms)
    }

    @Test fun `with no tailscale the stream waits quietly`() = runBlocking {
        val c = service().create()
        c.startCommand(0, 1)
        val w = withTimeout(20_000) { container.push.status.first { it is PushStatus.Waiting } } as PushStatus.Waiting
        assertEquals("Tailscale ist aus", w.reason)
        c.destroy()
        assertEquals(PushStatus.Off, container.push.status.value)
    }

    @Test fun `push switched off - the service ends at once and the stream never starts`() = runBlocking {
        container.settings.pushEnabled = false
        val c = service().create()
        c.startCommand(0, 1)
        delay(200)
        assertEquals(PushStatus.Off, container.push.status.value)
        assertTrue(shadowOf(c.get()).isStoppedBySelf)
        c.destroy()
        Unit
    }

    @Test fun `signed out - the service ends at once, boot and app start do not start it`() = runBlocking {
        signedIn(false)
        val c = service().create()
        c.startCommand(0, 1)
        delay(200)
        assertEquals(PushStatus.Off, container.push.status.value)
        assertTrue(shadowOf(c.get()).isStoppedBySelf)
        c.destroy()
        while (shadowOf(app as Application).nextStartedService != null) { /* drain */ }
        PushBootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        container.onForeground()
        assertNull(shadowOf(app as Application).nextStartedService)
    }

    @Test fun `when android refuses the foreground start the service just ends - no crash, no stream`() = runBlocking {
        val c = service().create()
        shadowOf(c.get()).setThrowInStartForeground(IllegalStateException("ForegroundServiceStartNotAllowedException"))
        c.startCommand(0, 1)
        delay(200)
        assertTrue(shadowOf(c.get()).isStoppedBySelf)
        assertEquals(PushStatus.Off, container.push.status.value)
        c.destroy()
        Unit
    }

    @Test fun `a second start keeps one stream`() {
        val c = service().create()
        c.startCommand(0, 1)
        c.startCommand(0, 2)
        assertNotNull(shadowOf(c.get()).lastForegroundNotification)
        c.destroy()
    }

    // ---- boot ----

    @Test fun `after boot and after an update the service is started when push is on`() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            container.settings.pushEnabled = true
            while (shadowOf(app as Application).nextStartedService != null) { /* drain */ }
            PushBootReceiver().onReceive(app, Intent(action))
            val started = shadowOf(app as Application).nextStartedService
            assertEquals(action, PushService::class.java.name, started?.component?.className)
        }
    }

    @Test fun `after boot with push off nothing starts`() {
        container.settings.pushEnabled = false
        while (shadowOf(app as Application).nextStartedService != null) { /* drain */ }
        PushBootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(shadowOf(app as Application).nextStartedService)
    }

    @Test fun `other broadcasts and empty intents are ignored without a crash`() {
        while (shadowOf(app as Application).nextStartedService != null) { /* drain */ }
        PushBootReceiver().onReceive(app, Intent("com.example.OTHER"))
        PushBootReceiver().onReceive(app, Intent())
        PushBootReceiver().onReceive(app, null)
        assertNull(shadowOf(app as Application).nextStartedService)
    }

    @Test fun `the app start starts the service once push is on, and not when it is off`() {
        while (shadowOf(app as Application).nextStartedService != null) { /* drain */ }
        container.settings.pushEnabled = true
        container.onForeground()
        assertEquals(PushService::class.java.name, shadowOf(app as Application).nextStartedService?.component?.className)

        container.settings.pushEnabled = false
        container.onForeground()
        assertNull(shadowOf(app as Application).nextStartedService)
    }
}
