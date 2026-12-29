package app.kiro.media

import android.graphics.Bitmap
import android.graphics.Color
import app.kiro.protocol.ConnectionLostException
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.ProfileAvatar
import app.kiro.protocol.ServerProfile
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal fun avatarFixture(color: Int, width: Int = 16, height: Int = 16): ProfileAvatar {
    val bytes = ByteArrayOutputStream()
    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
        eraseColor(color)
        compress(Bitmap.CompressFormat.PNG, 100, bytes)
        recycle()
    }
    return requireNotNull(profileAsset(Base64.getEncoder().encodeToString(bytes.toByteArray())))
}

internal fun profileAsset(encoded: String) = ProfileAvatar.parse(buildJsonObject {
    put("found", true)
    put("data", "data:image/png;base64,$encoded")
})

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgentAvatarsTest {
    private val ready = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
    private val row = ServerProfile("default", hasAvatar = true)

    @Test fun `the same profile in another login cannot see or republish the old in flight image`() = runTest {
        val late = CompletableDeferred<ProfileAvatar>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val old = AgentAvatars(backgroundScope, ready, dispatcher) { withContext(NonCancellable) { late.await() } }
        val next = AgentAvatars(backgroundScope, ready, dispatcher) { avatarFixture(Color.BLUE) }
        old.updateRoster(listOf(row))
        old.request(row.name)
        runCurrent()
        old.close()
        assertTrue(old.snapshot.value.available.isEmpty())
        next.updateRoster(listOf(row))
        next.request(row.name)
        runCurrent()
        late.complete(avatarFixture(Color.RED))
        runCurrent()
        assertNull(old.snapshot.value.images[row.name])
        assertEquals(Color.BLUE, next.snapshot.value.images[row.name]?.getPixel(0, 0))
        next.close()
        assertTrue(next.snapshot.value.images.isEmpty())
    }

    @Test fun `requests are gated by the live roster deduplicated and invalid rasters stay on the fallback`() = runTest {
        var calls = 0
        val store = AgentAvatars(backgroundScope, ready, StandardTestDispatcher(testScheduler)) {
            calls++
            // Correct PNG signature, no image chunks.
            profileAsset("iVBORw0KGgo=")
        }
        store.request(row.name)
        runCurrent()
        assertEquals(0, calls)
        store.updateRoster(listOf(row))
        store.request(row.name)
        store.request(row.name)
        runCurrent()
        assertEquals(1, calls)
        assertNull(store.snapshot.value.images[row.name])
        store.request(row.name)
        runCurrent()
        assertEquals(1, calls)
    }

    @Test fun `only decoded art within pixel bounds is held and removing a flag evicts it`() = runTest {
        val oversized = row.copy(name = "oversized")
        val store = AgentAvatars(backgroundScope, ready, StandardTestDispatcher(testScheduler)) {
            if (it == oversized.name) avatarFixture(Color.RED, 4_097, 1) else avatarFixture(Color.BLUE, 400, 200)
        }
        store.updateRoster(listOf(row, oversized))
        store.request(row.name)
        store.request(oversized.name)
        runCurrent()
        assertNull(store.snapshot.value.images[oversized.name])
        assertEquals(160, store.snapshot.value.images[row.name]?.width)
        assertEquals(80, store.snapshot.value.images[row.name]?.height)
        store.updateRoster(listOf(row.copy(hasAvatar = false), oversized))
        assertNull(store.snapshot.value.images[row.name])
    }

    @Test fun `a roster burst starts only two requests and discards queued work on close`() = runTest {
        val gate = CompletableDeferred<ProfileAvatar?>()
        val calls = mutableListOf<String>()
        val rows = (1..8).map { row.copy(name = "agent-$it") }
        val store = AgentAvatars(backgroundScope, ready, StandardTestDispatcher(testScheduler)) { profile ->
            calls += profile
            gate.await()
        }
        store.updateRoster(rows)
        rows.forEach { store.request(it.name) }
        runCurrent()
        assertEquals(listOf("agent-1", "agent-2"), calls)
        store.close()
        gate.complete(null)
        runCurrent()
        assertEquals(2, calls.size)
    }

    @Test fun `transient transport errors wait for another socket rather than retrying in a loop`() = runTest {
        var calls = 0
        val store = AgentAvatars(backgroundScope, ready, StandardTestDispatcher(testScheduler)) {
            if (++calls == 1) throw ConnectionLostException("offline")
            avatarFixture(Color.BLUE)
        }
        store.updateRoster(listOf(row))
        store.request(row.name)
        runCurrent()
        assertEquals(1, calls)
        assertNull(store.snapshot.value.images[row.name])
        ready.value = ConnectionState.Connected(2)
        runCurrent()
        assertEquals(2, calls)
        assertEquals(Color.BLUE, store.snapshot.value.images[row.name]?.getPixel(0, 0))
    }
}
