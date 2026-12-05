package app.kiro.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiro.AppContainer
import app.kiro.AppSession
import app.kiro.Contact
import app.kiro.voice.ControllerVoiceChat
import app.kiro.voice.Phase
import app.kiro.voice.VoiceConversation

/**
 * Hosts one talk-mode conversation for [contact]. Lives exactly as long as it is composed: leaving the screen,
 * the app lock, or [onEnded] drop it and with it the microphone, the speaker and every job. When the app is no
 * longer visible (home, screen off, another app) the conversation ends on ON_STOP; there is no background microphone.
 */
@Composable
fun TalkMode(
    container: AppContainer,
    session: AppSession,
    contact: Contact,
    onEnded: (notice: String?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope() // main thread; cancelled with the composition
    val conv = remember(session, contact.profile) {
        val kit = container.voiceFactory(session, scope)
        VoiceConversation(scope, ControllerVoiceChat(session.hub.controller(contact.profile)), kit.listener, kit.speaker,
            handsFree = container.settings.talkHandsFree, bargeIn = container.settings.talkBargeIn, bargeDetector = kit.bargeDetector,
        )
    }
    val ui by conv.ui.collectAsStateWithLifecycle()

    LaunchedEffect(conv) { conv.start() }
    LaunchedEffect(ui.phase) { if (ui.phase == Phase.ENDED) onEnded(ui.notice) }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, conv) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) conv.end() }
        owner.lifecycle.addObserver(observer)
        // Already stopped when this was composed (rare): never open the microphone then.
        if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) conv.end()
        onDispose {
            owner.lifecycle.removeObserver(observer)
            conv.end() // frees the microphone and the speaker, whichever way the screen goes away
        }
    }

    VoiceOverlay(
        contact = contact,
        ui = ui,
        onTap = conv::tap,
        onEnd = conv::end,
        onHandsFree = { on -> container.settings.talkHandsFree = on; conv.setHandsFree(on) },
        onBargeIn = { on -> container.settings.talkBargeIn = on; conv.setBargeIn(on) },
        onAcceptOffer = conv::acceptModelOffer,
    )
}
