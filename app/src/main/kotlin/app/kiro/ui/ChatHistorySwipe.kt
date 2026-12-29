package app.kiro.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** A right swipe starting in an inboard strip of the chat body; Android keeps its outer Back gesture. */
@Composable
internal fun Modifier.chatHistorySwipe(onOpen: (() -> Unit)?): Modifier {
    if (onOpen == null) return this
    val callback = rememberUpdatedState(onOpen)
    val density = LocalDensity.current
    val backInset = WindowInsets.systemGestures.getLeft(density, LayoutDirection.Ltr)
    return pointerInput(backInset) {
        val start = maxOf(24.dp.toPx(), backInset + 8.dp.toPx())
        val end = start + 56.dp.toPx()
        val commitDistance = 72.dp.toPx()
        awaitEachGesture {
            // Read Main after descendants; links and tap targets may consume the down, but a child drag wins on movement.
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            if (down.type != PointerType.Touch || down.position.x !in start..end) return@awaitEachGesture

            var horizontal = false
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Main).changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed) break
                val delta = change.position - down.position
                if (!change.pressed) {
                    if (horizontal && delta.x >= commitDistance && delta.x >= 1.5f * abs(delta.y)) {
                        change.consume()
                        callback.value()
                    }
                    break
                }
                if (!horizontal) {
                    // A long press belongs to selection, even if the finger then takes a large step to the right.
                    if (change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                    val slop = viewConfiguration.touchSlop
                    horizontal = delta.x > slop && delta.x >= 1.5f * abs(delta.y)
                    if (!horizontal && (abs(delta.y) > slop || delta.x < -slop)) break
                }
                if (horizontal) change.consume()
            }
        }
    }
}