package app.kiro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.wake.ProbeEvent
import app.kiro.wake.WakeTestState
import app.kiro.wake.WakeThreshold

/**
 * "Hey Kiro" testen (0.7). The microphone listens only while this sheet is on screen (no service); nothing is stored or sent.
 * Every try shows which of the three thresholds would have recognised the word, so "which one for my voice" is one sentence.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WakeTestSheet(state: WakeTestState, current: WakeThreshold, onStart: () -> Unit, onStop: () -> Unit, onUse: (WakeThreshold) -> Unit, onDismiss: () -> Unit) {
    // Closing the sheet in any way (also the system back, also a rotation) ends the microphone.
    DisposableEffect(Unit) { onDispose { onStop() } }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = KiroColors.Ground) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.ui_wake_test_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.ui_wake_test_intro),
                color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
            )
            state.error?.let { Text(it, color = KiroColors.Danger, style = MaterialTheme.typography.bodyMedium) }
            if (state.running) {
                val levelLabel = stringResource(R.string.ui_wake_test_level)
                LinearProgressIndicator(
                    progress = { state.level }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = levelLabel },
                    color = if (state.speech) KiroColors.Ok else KiroColors.Accent,
                )
                Text(stringResource(if (state.speech) R.string.ui_wake_test_hearing_you else R.string.ui_wake_test_listening), color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
            }
            if (state.attempts.isEmpty()) {
                if (state.running) Text(stringResource(R.string.ui_wake_test_no_attempt), color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
            } else {
                state.attempts.asReversed().forEach { a ->
                    val ok = a.event is ProbeEvent.Detected
                    Column {
                        Text(stringResource(if (ok) R.string.ui_wake_test_attempt_ok else R.string.ui_wake_test_attempt_miss, a.number), color = if (ok) KiroColors.Ok else KiroColors.Danger, style = MaterialTheme.typography.bodyMedium)
                        Text(a.summary(), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
                    }
                }
                val best = state.bestThreshold
                if (best != null) {
                    val verdict =
                        if (best == current) stringResource(R.string.ui_wake_test_verdict_current, best.label, state.recognizedAt(best), state.total)
                        else stringResource(R.string.ui_wake_test_verdict_best, best.label, state.recognizedAt(best), state.total, current.label, state.recognizedAt(current), state.total)
                    Text(verdict, style = MaterialTheme.typography.bodyMedium)
                    if (best != current) SecondaryButton(onClick = { onUse(best) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ui_wake_test_use, best.label)) }
                } else {
                    // No try was recognised at any threshold: say so instead of "alle".
                    Text(
                        stringResource(R.string.ui_wake_test_none, state.total),
                        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            if (state.running) SecondaryButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ui_wake_test_stop)) }
            else PrimaryButton(onClick = onStart, modifier = Modifier.fillMaxWidth()) { Text(stringResource(if (state.attempts.isEmpty()) R.string.ui_wake_test_start else R.string.ui_wake_test_again)) }
        }
    }
}
