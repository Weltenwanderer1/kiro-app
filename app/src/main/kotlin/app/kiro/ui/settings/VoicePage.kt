package app.kiro.ui.settings

import androidx.compose.runtime.Composable

/** "Speech & live mode": the recognizer with its models, the model for live conversations, and (0.14) the voice each agent speaks with. */
@Composable
fun VoicePageContent(speech: SpeechSettingsUi?, liveModel: LiveModelSettingsUi?, voice: VoiceChoiceUi? = null) {
    if (speech != null) SpeechSettings(speech)
    if (liveModel != null) LiveModelSettings(liveModel)
    if (voice != null) VoiceChoiceSettings(voice)
}
