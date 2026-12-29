package app.kiro.ui

import android.graphics.Color
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import app.kiro.AgentDirectory
import app.kiro.media.AgentAvatars
import app.kiro.media.avatarFixture
import app.kiro.media.profileAsset
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.ServerProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgentAvatarTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `same profile uses new scope and falls back while its asset is missing or invalid`() {
        val row = ServerProfile("default", hasAvatar = true)
        val contact = AgentDirectory.contact(row, "Buddy")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val connected = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        val first = AgentAvatars(scope, connected) { avatarFixture(Color.RED) }
        val second = AgentAvatars(scope, connected) { profileAsset("iVBORw0KGgo=") }
        val displayed = mutableStateOf(first)
        compose.setContent { KiroTheme { ProvideAgentAvatars(displayed.value) { AgentAvatar(contact) } } }
        try {
            compose.onNodeWithText("B").assertExists()
            compose.runOnIdle { first.updateRoster(listOf(row)) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("B").fetchSemanticsNodes().isEmpty() }
            compose.runOnIdle {
                first.close()
                displayed.value = second
                second.updateRoster(listOf(row))
            }
            compose.onNodeWithText("B").assertExists()
        } finally {
            compose.runOnIdle { first.close(); second.close(); scope.cancel() }
        }
    }
}
