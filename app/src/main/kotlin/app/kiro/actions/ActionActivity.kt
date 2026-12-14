package app.kiro.actions

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import app.kiro.KiroApplication
import app.kiro.R
import app.kiro.i18n.Lang

/**
 * The target of "Ausführen" in an action notification: a see-through Activity that runs the action and finishes at once.
 * It exists because Android refuses to start another Activity (clock, maps, dialer) from a receiver or service behind a
 * notification tap; an Activity of ours that was just started by the tap may. It carries the original message, so a tap
 * works even if the process was killed meanwhile; the engine validates it again (age, duplicates) before anything runs.
 */
class ActionActivity : Activity() {
    /** The chosen app language (0.9.12) for this activity's resources; the system's own choice on its own for 13+. */
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(Lang.wrap(newBase))

    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) done = true // recreated after a rotation or process death: never run twice
    }

    override fun onResume() {
        super.onResume()
        if (done) { finish(); return }
        done = true
        try {
            runIt(intent)
        } catch (e: Exception) {
            // The activity is invisible: the worst case is that nothing happens.
        }
        finish()
    }

    private fun runIt(i: Intent?) {
        val container = (application as? KiroApplication)?.container ?: return
        val id = i?.getStringExtra(ActionReceiver.EXTRA_INBOX_ID).orEmpty()
        val raw = i?.getStringExtra(ActionReceiver.EXTRA_RAW).orEmpty()
        if (id.isBlank() || raw.isBlank()) return
        // The phone is locked or the app's own lock would ask: nothing runs, the question stays open. Nobody sees the app here.
        if (container.actions.isBlocked()) { toast(Lang.s(R.string.act_toast_unlock_first)); return }
        when (val r = container.actions.approve(id, raw, AndroidPhone(this), i?.getStringExtra(ActionReceiver.EXTRA_SERVER))) {
            is ActionOutcome.Done -> toast(r.text)
            is ActionOutcome.Failed -> toast(r.text)
            ActionOutcome.NeedsDndAccess -> {
                toast(Lang.s(R.string.act_toast_dnd_access))
                openDndSettings()
            }
            null -> Unit // run before, declined or expired: the inbox says which
        }
    }

    private fun toast(text: String) = Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show()

    private fun openDndSettings() {
        val tries = listOf(
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        for (t in tries) {
            try {
                startActivity(t.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: Exception) {
                // next
            }
        }
    }
}
