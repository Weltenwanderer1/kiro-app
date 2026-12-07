package app.kiro.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalDensity

/**
 * 0.9: while the soft keyboard is up, the app's own listener ("Hey Kiro") lets go of the microphone, so the keyboard's voice
 * typing (FUTO Keyboard, Gboard) can use it: with two apps capturing, Android gives the audio to the app on top (that is Kiro)
 * and the keyboard hears silence. Draws nothing.
 */
@Composable
fun KeyboardMicrophoneYield(onKeyboardOpen: (Boolean) -> Unit) {
    val open = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    LaunchedEffect(open) { onKeyboardOpen(open) }
    DisposableEffect(Unit) { onDispose { onKeyboardOpen(false) } }
}
