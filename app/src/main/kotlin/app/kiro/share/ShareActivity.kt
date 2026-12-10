package app.kiro.share

import androidx.compose.ui.res.stringResource
import app.kiro.R
import app.kiro.i18n.Lang
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import app.kiro.Contact
import app.kiro.Contacts
import app.kiro.KiroApplication
import app.kiro.MainActivity
import app.kiro.attach.AttachmentTooLarge
import app.kiro.attach.DraftAttachment
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroTheme
import kotlinx.coroutines.launch

/** Receives text and files from Android's share sheet and asks which contact gets them. */
class ShareActivity : ComponentActivity() {
    /** The chosen app language (0.9.12) for this activity's resources; the system's own choice on its own for 13+. */
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(app.kiro.i18n.Lang.wrap(newBase))

    private var request: ShareRequest? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as KiroApplication).container
        request = parse(intent)
        val req = request
        if (req == null || req.isEmpty) {
            Toast.makeText(this, Lang.s(R.string.share_nothing), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (container.session.value == null) {
            Toast.makeText(this, Lang.s(R.string.share_login_first), Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return
        }
        setContent {
            KiroTheme {
                Box(Modifier.fillMaxSize().clickable { finish() }, contentAlignment = Alignment.BottomCenter) {
                    Picker(req, onPick = { deliver(it, req) })
                }
            }
        }
    }

    private fun deliver(contact: Contact, req: ShareRequest) {
        val container = (application as KiroApplication).container
        lifecycleScope.launch {
            val files = mutableListOf<DraftAttachment>()
            for (u in req.uris) {
                try {
                    files += container.attachments.stage(Uri.parse(u))
                } catch (e: AttachmentTooLarge) {
                    Toast.makeText(this@ShareActivity, Lang.s(R.string.share_skipped, e.message), Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this@ShareActivity, Lang.s(R.string.share_read_failed), Toast.LENGTH_LONG).show()
                }
            }
            container.session.value?.hub?.receiveShare(contact.profile, req.text, files)
            startActivity(MainActivity.intentFor(this@ShareActivity, contact.profile))
            finish()
        }
    }

    @Suppress("DEPRECATION")
    private fun parse(i: Intent): ShareRequest? {
        val streams = mutableListOf<String>()
        if (i.action == Intent.ACTION_SEND_MULTIPLE) {
            IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java)?.forEach { streams += it.toString() }
        } else {
            IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)?.let { streams += it.toString() }
        }
        val clip = i.clipData
        val clipUris = (0 until (clip?.itemCount ?: 0)).mapNotNull { clip?.getItemAt(it)?.uri?.toString() }
        return ShareParser.parse(i.action, i.getCharSequenceExtra(Intent.EXTRA_TEXT), i.getCharSequenceExtra(Intent.EXTRA_SUBJECT), streams, clipUris)
    }
}

@Composable
private fun Picker(req: ShareRequest, onPick: (Contact) -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(KiroColors.Surface, RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)).clickable(enabled = false) {}.padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(stringResource(R.string.share_title), style = MaterialTheme.typography.titleMedium)
        Text(
            buildString {
                if (req.text.isNotBlank()) append(req.text.take(80).replace('\n', ' '))
                if (req.uris.isNotEmpty()) append(if (isEmpty()) "" else " · ").append(stringResource(R.string.share_files, req.uris.size))
            },
            color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyMedium, maxLines = 2,
        )
        Contacts.all.forEach { c ->
            Row(
                Modifier.fillMaxWidth().background(KiroColors.SurfaceHigh, RoundedCornerShape(16.dp)).clickable { onPick(c) }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(36.dp).background(c.color.copy(alpha = 0.2f), CircleShape), contentAlignment = Alignment.Center) {
                    Text(c.initial, color = c.color, style = MaterialTheme.typography.titleMedium)
                }
                Column(Modifier.padding(start = 12.dp)) {
                    Text(c.name, style = MaterialTheme.typography.bodyLarge)
                    Text(c.tagline, color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
