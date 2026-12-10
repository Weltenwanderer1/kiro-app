package app.kiro.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiro.AppContainer
import app.kiro.AppSession
import app.kiro.Contact
import app.kiro.Contacts
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.voice.Origin

/**
 * The window onto the one conversation that [AppContainer.talk] owns. It does not own the microphone: leaving the screen
 * (home, screen off, lock) no longer ends the conversation - the host keeps it going inside the microphone foreground service
 * and ends it itself (Beenden, "Tschüss Kiro"/"Ende", two minutes without speech, a call, a failure, sign-out). Only the end of
 * the conversation closes this overlay ([onEnded]). A conversation that "Hey Kiro" started appears here when the app is opened.
 */
@Composable
fun TalkMode(
    container: AppContainer,
    @Suppress("UNUSED_PARAMETER") session: AppSession,
    contact: Contact,
    onEnded: (notice: String?) -> Unit,
) {
    val host = container.talk
    val state by host.state.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current

    // Only a conversation that was running while this window was open can end it (the state may still carry the last one's end).
    var seenActive by remember { mutableStateOf(host.active) }
    val alreadyRunning = remember { host.active }

    LaunchedEffect(host) {
        if (alreadyRunning) return@LaunchedEffect
        // Never open the microphone for a screen that is not visible (rare: the app went away between the tap and here).
        val visible = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (!visible) onEnded(null)
        else if (host.begin(contact.profile, Origin.APP)) seenActive = true // even if it ended again at once, `ended` says so
        else onEnded(Lang.s(R.string.ui_talk_start_failed))
    }
    LaunchedEffect(state.active, state.ended) {
        if (state.active) seenActive = true
        else if (seenActive) onEnded(state.ended?.notice)
    }

    VoiceOverlay(
        contact = Contacts.byProfile(state.profile ?: contact.profile),
        ui = state.ui,
        onTap = host::tap,
        onEnd = { host.end() },
        onHandsFree = { on -> container.settings.talkHandsFree = on; host.setHandsFree(on) },
        onBargeIn = { on -> container.settings.talkBargeIn = on; host.setBargeIn(on) },
        onAcceptOffer = host::acceptModelOffer,
    )
}
