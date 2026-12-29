package app.kiro.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kiro.Contact
import app.kiro.media.AgentAvatars

private val LocalAgentAvatars = staticCompositionLocalOf<AgentAvatars?> { null }

@Composable
fun ProvideAgentAvatars(avatars: AgentAvatars, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalAgentAvatars provides avatars, content = content)
}

/** Decorative artwork next to an agent's accessible name; a letter until a valid image is available. */
@Composable
fun AgentAvatar(contact: Contact, modifier: Modifier = Modifier, size: Dp = 40.dp, largeFallback: Boolean = false) {
    val avatars = LocalAgentAvatars.current
    // A collector's remembered value must not survive a login/scope replacement, even for the same profile ID.
    val bitmap = if (avatars != null) key(avatars) {
        val snapshot by avatars.snapshot.collectAsState()
        val available = contact.profile in snapshot.available
        LaunchedEffect(contact.profile, available) { if (available) avatars.request(contact.profile) }
        snapshot.images[contact.profile]
    } else null
    if (bitmap == null) {
        Avatar(
            contact.initial, contact.color, modifier, size,
            style = if (largeFallback) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleSmall,
            fillAlpha = if (largeFallback) 0.18f else 0.2f,
        )
    } else {
        Image(
            bitmap = remember(bitmap) { bitmap.asImageBitmap() },
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier.size(size).clip(CircleShape),
        )
    }
}
