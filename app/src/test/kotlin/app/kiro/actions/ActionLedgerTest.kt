package app.kiro.actions

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActionLedgerTest {
    private fun prefs() = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("ledger-test", Context.MODE_PRIVATE)

    @Test fun `an id is accepted once, also in a new process`() {
        val a = PrefsActionLedger(prefs())
        assertTrue(a.receive("one"))
        assertFalse(a.receive("one"))
        val b = PrefsActionLedger(prefs()) // restart: a new object on the same file
        assertFalse("remembered across the restart", b.receive("one"))
        assertTrue(b.receive("two"))
    }

    @Test fun `settled stays settled across a restart`() {
        val a = PrefsActionLedger(prefs())
        a.receive("one")
        assertTrue(a.settle("one"))
        assertFalse(a.settle("one"))
        assertFalse(PrefsActionLedger(prefs()).settle("one"))
    }

    @Test fun `settling an id never seen works once`() {
        val a = PrefsActionLedger(prefs())
        assertTrue(a.settle("fresh"))
        assertFalse(a.settle("fresh"))
        assertFalse(a.receive("fresh"))
    }

    @Test fun `only the last 200 ids are kept`() {
        val a = PrefsActionLedger(prefs())
        for (i in 1..(ActionLedger.LIMIT + 30)) a.receive("id$i")
        val b = PrefsActionLedger(prefs())
        assertTrue("oldest forgotten", b.receive("id1"))
        assertFalse("newest kept", b.receive("id${ActionLedger.LIMIT + 30}"))
    }

    @Test fun `clear forgets everything`() {
        val a = PrefsActionLedger(prefs())
        a.receive("one")
        a.clear()
        assertTrue(PrefsActionLedger(prefs()).receive("one"))
    }

    @Test fun `a damaged file is an empty ledger`() {
        prefs().edit().putString("ids", "\n\n   \nnoflag\n x 1\nok 1").commit()
        val a = PrefsActionLedger(prefs())
        assertFalse(a.receive("ok"))
        assertTrue(a.receive("noflag"))
    }

    @Test fun `the memory ledger behaves the same`() {
        val m = MemoryActionLedger()
        assertTrue(m.receive("a"))
        assertFalse(m.receive("a"))
        assertTrue(m.settle("a"))
        assertFalse(m.settle("a"))
        for (i in 1..(ActionLedger.LIMIT + 5)) m.receive("x$i")
        assertTrue(m.receive("a"))
    }
}
