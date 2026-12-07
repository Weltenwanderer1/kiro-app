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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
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
            Text("„Hey Kiro“ testen", style = MaterialTheme.typography.titleMedium)
            Text(
                "Das Mikrofon hört nur, solange dieses Fenster offen ist. Nichts wird gespeichert oder gesendet, und Kiro startet kein Gespräch. Sag „Hey Kiro“ in deiner normalen Stimme, aus der Entfernung, aus der du es sonst sagst.",
                color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
            )
            state.error?.let { Text(it, color = KiroColors.Danger, style = MaterialTheme.typography.bodyMedium) }
            if (state.running) {
                LinearProgressIndicator(
                    progress = { state.level }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Lautstärke" },
                    color = if (state.speech) KiroColors.Ok else KiroColors.Accent,
                )
                Text(if (state.speech) "Ich höre dich …" else "Ich höre zu – sag „Hey Kiro“", color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
            }
            if (state.attempts.isEmpty()) {
                if (state.running) Text("Noch kein Versuch.", color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
            } else {
                state.attempts.asReversed().forEach { a ->
                    val ok = a.event is ProbeEvent.Detected
                    Column {
                        Text("Versuch ${a.number}: " + if (ok) "erkannt" else "nicht erkannt", color = if (ok) KiroColors.Ok else KiroColors.Danger, style = MaterialTheme.typography.bodyMedium)
                        Text(a.summary(), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
                    }
                }
                val best = state.bestThreshold
                if (best != null) {
                    val verdict =
                        if (best == current) "Deine Stufe „${best.label}“: ${state.recognizedAt(best)} von ${state.total} erkannt."
                        else "Am meisten erkennt die Stufe „${best.label}“: ${state.recognizedAt(best)} von ${state.total} erkannt (jetzt gewählt: „${current.label}“: ${state.recognizedAt(current)} von ${state.total})."
                    Text(verdict, style = MaterialTheme.typography.bodyMedium)
                    if (best != current) SecondaryButton(onClick = { onUse(best) }, modifier = Modifier.fillMaxWidth()) { Text("Stufe „${best.label}“ übernehmen") }
                } else {
                    // No try was recognised at any threshold: say so instead of "alle".
                    Text(
                        "Bei keiner Stufe erkannt (0 von ${state.total}): näher ans Mikrofon, langsamer und deutlich „Hey Kiro“ sagen. Hilft das nicht, passt das Erkennungsmodell (Englisch) nicht zu deiner Aussprache.",
                        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            if (state.running) SecondaryButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("Test beenden") }
            else PrimaryButton(onClick = onStart, modifier = Modifier.fillMaxWidth()) { Text(if (state.attempts.isEmpty()) "Test starten" else "Nochmal testen") }
        }
    }
}
