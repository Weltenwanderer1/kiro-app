package app.kiro.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.kiro.MainActivity
import app.kiro.R
import app.kiro.voice.TalkIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The home screen widget: size variants, only a number on it, and where the three taps lead. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WidgetTest {
    private val ctx: Application = ApplicationProvider.getApplicationContext()

    private fun texts(v: View): List<String> = when (v) {
        is TextView -> listOf(v.text.toString())
        is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
        else -> emptyList()
    }

    private fun find(v: View, id: Int): View? = if (v.id == id) v else (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it), id) } }

    private fun inflate(variant: WidgetSizes.Variant, unread: Int): View =
        KiroWidget.variantViews(ctx, variant, WidgetText.countLine(unread)).apply(ctx, FrameLayout(ctx))

    @Test fun theCountLineIsOnlyANumberInWords() {
        assertEquals("Keine neuen Mitteilungen", WidgetText.countLine(0))
        assertEquals("Keine neuen Mitteilungen", WidgetText.countLine(-3))
        assertEquals("1 neue Mitteilung", WidgetText.countLine(1))
        assertEquals("7 neue Mitteilungen", WidgetText.countLine(7))
    }

    @Test fun theCountAppearsFromThreeColumnsOn() {
        val withCount = WidgetSizes.variants.filter { WidgetSizes.showsCount(it.second) }
        assertTrue(withCount.isNotEmpty())
        assertTrue("never below three columns", withCount.all { it.first.width >= WidgetSizes.THREE_COLUMNS_DP })
        val without = WidgetSizes.variants.filterNot { WidgetSizes.showsCount(it.second) }
        assertTrue(without.any { it.first.width < WidgetSizes.THREE_COLUMNS_DP })
        assertEquals("two columns, one row is the default size", WidgetSizes.Variant.SMALL, WidgetSizes.variants.first().second)
    }

    @Test fun everyVariantInflatesAndSaysNothingButLabelsAndTheCount() {
        val allowed = setOf("Kiro", "Reden", "Schreiben", "3 neue Mitteilungen", "Keine neuen Mitteilungen")
        for (v in WidgetSizes.Variant.values()) {
            val root = inflate(v, 3)
            val t = texts(root)
            assertTrue("$v: $t", t.all { it in allowed })
            assertTrue("$v has both buttons", t.containsAll(listOf("Reden", "Schreiben")))
            val count = find(root, R.id.widget_count)
            if (WidgetSizes.showsCount(v)) {
                assertEquals(View.VISIBLE, count!!.visibility)
                assertEquals("3 neue Mitteilungen", (count as TextView).text.toString())
            } else {
                assertTrue("$v: no visible count", count == null || count.visibility != View.VISIBLE)
            }
        }
    }

    @Test fun theThreeTapsLeadToTalkWriteAndTheInbox() {
        val root = inflate(WidgetSizes.Variant.TALL_WITH_COUNT, 2)
        find(root, R.id.widget_talk)!!.performClick()
        val talk = shadowOf(ctx).nextStartedActivity
        assertEquals(TalkIntent.ACTION, talk.action)
        assertEquals(MainActivity::class.java.name, talk.component!!.className)

        find(root, R.id.widget_write)!!.performClick()
        val write = shadowOf(ctx).nextStartedActivity
        assertEquals(WriteIntent.ACTION, write.action)
        assertTrue(WriteIntent.isWrite(write))
        assertFalse(TalkIntent.isTalk(write))

        find(root, R.id.widget_count)!!.performClick()
        val inbox = shadowOf(ctx).nextStartedActivity
        assertEquals("", inbox.getStringExtra(MainActivity.EXTRA_INBOX))
        assertNull(inbox.action)
    }

    @Test fun placedWidgetsFollowTheCountAndTheCountIsKept() {
        val shadow = shadowOf(AppWidgetManager.getInstance(ctx))
        val id = shadow.createWidget(KiroWidgetProvider::class.java, R.layout.widget_kiro_small)
        KiroWidget.refresh(ctx, 5)
        assertEquals(5, WidgetCount(ctx).unread)
        assertTrue("widget was redrawn", shadow.getViewFor(id) != null)
        KiroWidget.refresh(ctx, 0)
        assertEquals(0, WidgetCount(ctx).unread)
        WidgetCount(ctx).unread = -4
        assertEquals("never negative", 0, WidgetCount(ctx).unread)
    }

    @Test fun theProviderDrawsFromTheStoredCountWhenTheAppIsNotRunning() {
        WidgetCount(ctx).unread = 4
        val mgr = AppWidgetManager.getInstance(ctx)
        val shadow = shadowOf(mgr)
        val id = shadow.createWidget(KiroWidgetProvider::class.java, R.layout.widget_kiro_small)
        KiroWidgetProvider().onUpdate(ctx, mgr, intArrayOf(id))
        assertTrue(shadow.getViewFor(id) != null)
    }

    @Test fun theWidgetNeedsNoPermissionAndTheManifestAsksForNone() {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
        val perms = info.requestedPermissions.orEmpty().toSet()
        assertFalse(perms.any { it.contains("BIND_APPWIDGET") })
    }
}
