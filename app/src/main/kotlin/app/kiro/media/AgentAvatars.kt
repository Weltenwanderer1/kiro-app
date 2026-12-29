package app.kiro.media

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import androidx.annotation.MainThread
import app.kiro.protocol.ConnectionLostException
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.GatewayClient
import app.kiro.protocol.NotConnectedException
import app.kiro.protocol.ProfileAvatar
import app.kiro.protocol.RpcException
import app.kiro.protocol.ServerProfile
import app.kiro.protocol.ServerProfiles
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** One login's live roster and memory-only artwork. Construct and close with the owning AppSession. */
class AgentAvatars internal constructor(
    private val scope: CoroutineScope,
    private val connection: StateFlow<ConnectionState>,
    private val decoderDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val fetch: suspend (String) -> ProfileAvatar?,
) {
    constructor(scope: CoroutineScope, client: GatewayClient) : this(scope, client.state, fetch = { ServerProfiles.avatar(client, it) })

    internal data class Snapshot(val available: Set<String> = emptySet(), val images: Map<String, Bitmap> = emptyMap())
    private val _snapshot = MutableStateFlow(Snapshot())
    internal val snapshot = _snapshot.asStateFlow()
    private val workers = Semaphore(2)
    // One slot per profile, including negative answers; all slots belong to this login only.
    private val requests = mutableMapOf<String, Job>()
    private var closed = false

    @MainThread
    fun updateRoster(profiles: List<ServerProfile>) {
        if (closed) return
        val available = profiles.asSequence().take(ServerProfiles.MAX_PROFILES).filter { it.hasAvatar }.map { it.name }.toSet()
        for (profile in requests.keys - available) requests.remove(profile)?.cancel()
        _snapshot.value = Snapshot(available, _snapshot.value.images.filterKeys { it in available })
    }

    @MainThread
    internal fun request(profile: String) {
        if (closed || profile !in _snapshot.value.available || profile in requests) return
        val request = scope.launch(start = CoroutineStart.LAZY) {
            var lastLink: Int? = null
            while (true) {
                val link = connection.filterIsInstance<ConnectionState.Connected>().first { it.link != lastLink }
                lastLink = link.link
                val bitmap = try {
                    workers.withPermit {
                        if (connection.value != link) throw NotConnectedException()
                        fetch(profile)?.let { asset -> withContext(decoderDispatcher) { decode(asset) } }
                    }
                } catch (_: ConnectionLostException) {
                    continue // retry only after reconnect, never in a tight loop on an unavailable server
                } catch (_: NotConnectedException) {
                    continue
                } catch (_: RpcException) {
                    return@launch // older/unsupported server, missing profile, etc.; keep the fallback
                }
                ensureActive() // a fetch/decode that completes after roster removal or logout cannot publish
                if (bitmap != null) {
                    val live = _snapshot.value
                    _snapshot.value = live.copy(images = live.images + (profile to bitmap))
                }
                return@launch
            }
        }
        requests[profile] = request
        request.start()
    }

    @MainThread
    fun close() {
        closed = true
        requests.values.forEach { it.cancel() }
        requests.clear()
        _snapshot.value = Snapshot()
        // Do not recycle: Compose may still be drawing the previous frame. There are no disk writes.
    }

    private fun decode(asset: ProfileAvatar): Bitmap? {
        return try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(asset.bytes))) { decoder, info, _ ->
                val (width, height) = info.size.let { it.width to it.height }
                require(info.mimeType == asset.mime && width in 1..MAX_SOURCE_EDGE && height in 1..MAX_SOURCE_EDGE &&
                    width * height <= MAX_SOURCE_PIXELS)
                val scale = minOf(1f, CACHE_EDGE.toFloat() / maxOf(width, height))
                decoder.setTargetSize((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                decoder.setOnPartialImageListener { false }
            }.takeIf { it.width <= CACHE_EDGE && it.height <= CACHE_EDGE && it.allocationByteCount <= CACHE_EDGE * CACHE_EDGE * 4 }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val MAX_SOURCE_EDGE = 4096
        const val MAX_SOURCE_PIXELS = 4_194_304
        const val CACHE_EDGE = 160 // at most 64 x 160 x 160 x 4 bytes in the decoded cache (6.25 MiB)
    }
}
