package app.kiro.widget

import app.kiro.i18n.Lang
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import app.kiro.MainActivity
import app.kiro.R
import app.kiro.voice.TalkIntent

/** "Schreiben" of the widget: the Kiro chat with the keyboard up. Handled by [MainActivity] behind the app lock like the talk mode. */
object WriteIntent {
    const val ACTION = "app.kiro.action.WRITE"

    fun create(context: Context): Intent =
        Intent(context, MainActivity::class.java).setAction(ACTION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun isWrite(intent: Intent?): Boolean = intent?.action == ACTION
}

/**
 * What the widget says. Only ever a number: no title, no text of a message, nothing that could be read over the shoulder or
 * on a lock screen. This is the single place where widget text is made, and it takes nothing but the count.
 */
object WidgetText {
    fun countLine(unread: Int): String =
        if (unread <= 0) Lang.s(R.string.widget_count_none) else Lang.n(R.plurals.widget_count, unread)
}

/** The sizes the widget is drawn for, and which of them show the count line ("ab 3 Spalten"). */
object WidgetSizes {
    /** Width of a launcher cell grid: n columns are about 70·n − 30 dp wide. */
    const val THREE_COLUMNS_DP = 180f
    const val TWO_ROWS_DP = 110f

    enum class Variant { SMALL, WIDE, TALL, TALL_WITH_COUNT }

    /** What the launcher gets to choose from: the largest entry that fits the real size is used. */
    val variants: List<Pair<SizeF, Variant>> = listOf(
        SizeF(110f, 40f) to Variant.SMALL,
        SizeF(THREE_COLUMNS_DP, 40f) to Variant.WIDE,
        SizeF(110f, TWO_ROWS_DP) to Variant.TALL,
        SizeF(THREE_COLUMNS_DP, TWO_ROWS_DP) to Variant.TALL_WITH_COUNT,
    )

    fun showsCount(v: Variant) = v == Variant.WIDE || v == Variant.TALL_WITH_COUNT
}

/** The count the widget shows, kept so a widget added while the app is not running still has it. A number, nothing else. */
class WidgetCount(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("kiro_widget", Context.MODE_PRIVATE)
    var unread: Int
        get() = prefs.getInt("unread", 0).coerceAtLeast(0)
        set(v) { prefs.edit().putInt("unread", v.coerceAtLeast(0)).apply() }
}

object KiroWidget {
    /** Draws every placed widget with [unread]; called when the inbox changes (no timer) and when a widget is placed or resized. */
    fun refresh(context: Context, unread: Int) {
        try {
            val app = context.applicationContext
            WidgetCount(app).unread = unread
            val mgr = AppWidgetManager.getInstance(app)
            val ids = mgr.getAppWidgetIds(ComponentName(app, KiroWidgetProvider::class.java))
            for (id in ids) mgr.updateAppWidget(id, build(app, unread))
        } catch (t: Throwable) {
            // A widget that cannot be drawn is not worth the app.
        }
    }

    /** Draws every placed widget again from the stored count (after a language switch the texts change, the number does not). */
    fun refresh(context: Context) = refresh(context, WidgetCount(context.applicationContext).unread)

    /** minSdk is 31: the launcher gets every variant and picks the one that fits the real size, also while the user resizes. */
    fun build(context: Context, unread: Int): RemoteViews {
        val line = WidgetText.countLine(unread)
        return RemoteViews(WidgetSizes.variants.associate { (size, v) -> size to variantViews(context, v, line) })
    }

    internal fun variantViews(context: Context, v: WidgetSizes.Variant, line: String): RemoteViews {
        val layout = when (v) {
            WidgetSizes.Variant.SMALL -> R.layout.widget_kiro_small
            WidgetSizes.Variant.WIDE -> R.layout.widget_kiro_wide
            WidgetSizes.Variant.TALL, WidgetSizes.Variant.TALL_WITH_COUNT -> R.layout.widget_kiro_tall
        }
        val views = RemoteViews(context.packageName, layout)
        views.setOnClickPendingIntent(R.id.widget_talk, open(context, 1, TalkIntent.create(context)))
        views.setOnClickPendingIntent(R.id.widget_write, open(context, 2, WriteIntent.create(context)))
        views.setOnClickPendingIntent(R.id.widget_icon, open(context, 4, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)))
        if (v == WidgetSizes.Variant.WIDE || v == WidgetSizes.Variant.TALL || v == WidgetSizes.Variant.TALL_WITH_COUNT) {
            views.setViewVisibility(R.id.widget_count, if (WidgetSizes.showsCount(v)) View.VISIBLE else View.GONE)
        }
        if (WidgetSizes.showsCount(v)) {
            views.setTextViewText(R.id.widget_count, line)
            // Tapping the line opens the inbox ("" = no particular message).
            views.setOnClickPendingIntent(R.id.widget_count, open(context, 3, MainActivity.inboxIntent(context, "")))
        }
        return views
    }

    private fun open(context: Context, requestCode: Int, intent: Intent): PendingIntent =
        PendingIntent.getActivity(context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}

/** The widget "Kiro" on the home screen. Draws from the stored count; the live count arrives through [KiroWidget.refresh]. */
class KiroWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        try {
            val unread = WidgetCount(context).unread
            for (id in appWidgetIds) appWidgetManager.updateAppWidget(id, KiroWidget.build(context, unread))
        } catch (t: Throwable) {
            // see KiroWidget.refresh
        }
    }
}
