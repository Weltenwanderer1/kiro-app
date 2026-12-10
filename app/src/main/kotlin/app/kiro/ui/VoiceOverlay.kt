package app.kiro.ui

import androidx.compose.ui.res.stringResource
import app.kiro.i18n.Lang
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.Contact
import app.kiro.R
import app.kiro.voice.Phase
import app.kiro.voice.VoiceUi

/** The status line under the big button. */
fun voiceStatus(ui: VoiceUi): String = when (ui.phase) {
    Phase.IDLE -> ""
    Phase.LISTENING -> Lang.s(if (ui.recognizing) R.string.ui_voice_moment else R.string.ui_voice_listening)
    Phase.THINKING -> Lang.s(R.string.ui_voice_thinking)
    Phase.SPEAKING -> Lang.s(R.string.ui_voice_speaking)
    Phase.PAUSED -> Lang.s(R.string.ui_voice_paused)
    Phase.ENDED -> ""
}

/** What the big button does right now; doubles as its accessibility label. */
fun voiceButtonLabel(ui: VoiceUi): String = when (ui.phase) {
    Phase.LISTENING -> Lang.s(if (ui.partial.isNotBlank() && !ui.recognizing) R.string.chat_send else R.string.ui_voice_pause_listening)
    Phase.THINKING, Phase.SPEAKING -> Lang.s(R.string.ui_voice_interrupt)
    else -> Lang.s(R.string.ui_voice_resume)
}

/**
 * Full-screen talk mode: one big state, one big button (send / interrupt / go on), "Beenden" and the hands-free
 * switch. Keeps the screen on while it is shown; back also ends it.
 */
@Composable
fun VoiceOverlay(
    contact: Contact,
    ui: VoiceUi,
    onTap: () -> Unit,
    onEnd: () -> Unit,
    onHandsFree: (Boolean) -> Unit,
    onBargeIn: (Boolean) -> Unit,
    onAcceptOffer: () -> Unit,
) {
    KeepScreenOn()
    BackHandler(onBack = onEnd)
    Column(
        Modifier.fillMaxSize().background(KiroColors.Ground).statusBarsPadding().navigationBarsPadding()
            .pointerInput(Unit) { detectTapGestures { } }, // the chat below must not receive taps
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(contact.name, style = MaterialTheme.typography.titleMedium, color = contact.color, modifier = Modifier.weight(1f).padding(start = 8.dp))
            TextButton(onClick = onEnd) { Text(stringResource(R.string.ui_voice_end)) }
        }

        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(voiceStatus(ui), style = MaterialTheme.typography.headlineSmall, color = KiroColors.Text, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
            val shown = if (ui.phase == Phase.LISTENING) ui.partial else if (ui.phase == Phase.THINKING || ui.phase == Phase.SPEAKING) ui.sent else ""
            Box(Modifier.height(96.dp).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Text(shown, style = MaterialTheme.typography.bodyLarge, color = KiroColors.TextDim, textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(16.dp))
            BigButton(ui, contact, onTap)
            Spacer(Modifier.height(20.dp))
            ui.notice?.let {
                Text(it, color = KiroColors.Danger, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 8.dp))
            }
            if (ui.modelOffer) TextButton(onClick = onAcceptOffer) { Text(stringResource(R.string.ui_voice_model_offer)) }
        }

        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ui_voice_hands_free))
                Text(stringResource(R.string.ui_voice_hands_free_note), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
            }
            Switch(checked = ui.handsFree, onCheckedChange = onHandsFree)
        }
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ui_voice_barge_in))
                Text(stringResource(R.string.ui_voice_barge_in_note), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
            }
            Switch(checked = ui.bargeIn, onCheckedChange = onBargeIn)
        }
    }
}

@Composable
private fun BigButton(ui: VoiceUi, contact: Contact, onTap: () -> Unit) {
    val label = voiceButtonLabel(ui)
    val active = ui.phase == Phase.LISTENING
    Box(
        Modifier.size(132.dp)
            .background(if (active) contact.color else KiroColors.SurfaceHigh, CircleShape)
            .semantics { contentDescription = label }
            .clickable(onClick = onTap),
        contentAlignment = Alignment.Center,
    ) {
        val tint = if (active) KiroColors.Ground else KiroColors.Accent
        when {
            ui.phase == Phase.THINKING || ui.phase == Phase.SPEAKING ->
                Box(Modifier.size(34.dp).background(tint, RoundedCornerShape(5.dp))) // the same square as the chat's stop button
            ui.phase == Phase.LISTENING && ui.partial.isNotBlank() && !ui.recognizing ->
                Icon(Icons.Default.Send, contentDescription = null, tint = tint, modifier = Modifier.size(54.dp))
            else -> Icon(painterResource(R.drawable.ic_mic), contentDescription = null, tint = tint, modifier = Modifier.size(60.dp))
        }
    }
}

/** The screen stays on for as long as the talk mode is visible (and only then). */
@Composable
fun KeepScreenOn() {
    val activity = LocalContext.current.hostActivity()
    DisposableEffect(activity) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

private tailrec fun Context.hostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.hostActivity()
    else -> null
}
