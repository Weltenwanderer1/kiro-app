package app.kiro.crash

import app.kiro.i18n.Lang
import app.kiro.R
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The emergency exit for a crash report (0.9.2). Runs in its own process (`:crash`), is built from classic views only - no
 * Compose, no AppContainer, no Settings, nothing from the rest of the app - so it still opens when the app itself dies at start.
 * Opened by the crash handler (a crash within [CrashReport.STARTUP_WINDOW_MS] of the process start) and by the launcher shortcut
 * "Absturzbericht" (long-press on the icon; the only way after a native crash).
 */
class CrashActivity : Activity() {
    /** The chosen app language (0.9.12) for this activity's resources; the system's own choice on its own for 13+. */
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(app.kiro.i18n.Lang.wrap(newBase))

    lateinit var reportView: TextView
        private set
    lateinit var sendButton: Button
        private set
    lateinit var openButton: Button
        private set

    private var report: CrashReport.Report = CrashReport.Report("", false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        report = CrashReport.collect(this)
        setContentView(buildView())
    }

    private fun buildView(): View {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(GROUND)
            // Edge-to-edge since API 35: keep the content out of the system bars.
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        val title = TextView(this).apply {
            text = Lang.s(if (report.hasNativeCrash) R.string.crash_title_native else R.string.crash_title)
            setTextColor(TEXT)
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(pad, pad, pad, dp(4))
        }
        val hint = TextView(this).apply {
            text = Lang.s(R.string.crash_hint)
            setTextColor(TEXT_SOFT)
            textSize = 14f
            setPadding(pad, 0, pad, pad)
        }
        reportView = TextView(this).apply {
            text = report.text
            setTextColor(TEXT)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(this).apply {
            addView(reportView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setBackgroundColor(SURFACE)
        }
        sendButton = pill(Lang.s(R.string.crash_send), filled = true) { send() }
        openButton = pill(Lang.s(R.string.crash_open_anyway), filled = false) { openKiro() }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(sendButton, buttonParams())
            addView(openButton, buttonParams().apply { topMargin = dp(8) })
        }
        root.addView(title)
        root.addView(hint)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buttons)
        return root
    }

    private fun send() {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, Lang.s(R.string.crash_report_title))
            .putExtra(Intent.EXTRA_TEXT, report.text)
        startActivity(Intent.createChooser(intent, Lang.s(R.string.crash_send)))
    }

    /** Starts the app itself (main process) in a fresh task. If it crashes again within seconds, this screen comes back. */
    private fun openKiro() {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finishAndRemoveTask()
    }

    private fun pill(label: String, filled: Boolean, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        minHeight = dp(48)
        setTextColor(if (filled) GROUND else TEXT)
        background = GradientDrawable().apply {
            cornerRadius = dp(26).toFloat()
            if (filled) setColor(TEXT) else { setColor(Color.TRANSPARENT); setStroke(dp(1), HAIRLINE) }
        }
        setOnClickListener { onClick() }
    }

    private fun buttonParams() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        // The X look of the app (ui/Theme.kt), repeated here on purpose: this screen must not load Compose.
        private val GROUND = Color.parseColor("#000000")
        private val SURFACE = Color.parseColor("#16181C")
        private val HAIRLINE = Color.parseColor("#2F3336")
        private val TEXT = Color.parseColor("#E7E9EA")
        private val TEXT_SOFT = Color.parseColor("#8B98A5")

        fun intent(context: android.content.Context) = Intent(context, CrashActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}
