package app.kiro.crash

import app.kiro.KiroApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The Application of the `:crash` process builds no container and installs no crash handler of its own (0.9.2). */
class CrashProcessApp : KiroApplication() {
    override fun currentProcessName() = "app.kiro.debug:crash"
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = CrashProcessApp::class)
class CrashProcessTest {
    companion object {
        private val sentinel = Thread.UncaughtExceptionHandler { _, _ -> }

        // Runs before the Application of the test is created: if its onCreate installed the CrashLog handler, the sentinel is gone.
        @JvmStatic @org.junit.BeforeClass fun plantSentinel() = Thread.setDefaultUncaughtExceptionHandler(sentinel)
    }

    @Test fun `no container and no handler in the crash process`() {
        val app = RuntimeEnvironment.getApplication() as KiroApplication
        try {
            app.container
            fail("im :crash-Prozess darf es keinen AppContainer geben")
        } catch (_: UninitializedPropertyAccessException) {
        }
        // No crash handler of its own: nothing reopens the report from inside the report process.
        assertSame(sentinel, Thread.getDefaultUncaughtExceptionHandler())
    }

    @Test fun `process name check`() {
        assertTrue(KiroApplication.isCrashProcess("app.kiro:crash"))
        assertTrue(KiroApplication.isCrashProcess("app.kiro.debug:crash"))
        assertFalse(KiroApplication.isCrashProcess("app.kiro"))
        assertFalse(KiroApplication.isCrashProcess(null))
    }
}
