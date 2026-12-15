package app.kiro.ui.settings

import androidx.compose.runtime.Composable

/** "Speech & live mode": the recognizer with its models, and the model for live conversations. */
@Composable
fun VoicePageContent(speech: SpeechSettingsUi?, liveModel: LiveModelSettingsUi?) {
    if (speech != null) SpeechSettings(speech)
    if (liveModel != null) LiveModelSettings(liveModel)
}
