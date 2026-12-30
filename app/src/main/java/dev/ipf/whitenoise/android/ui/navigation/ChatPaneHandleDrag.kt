package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import kotlin.math.sign

/**
 * Reports sideways drags on the divider's handle and leaves every other touch to the pane under it. [onMove] gets
 * the distance towards the end side, so it is mirrored right to left. The topmost pointer input normally takes all
 * touches in its bounds, and the handle would then swallow taps on a button or row that it lies over, such as the
 * composer's while the keyboard is open.
 */
@Composable
internal fun Modifier.chatPaneHandleDrag(
    interactions: MutableInteractionSource,
    onStart: () -> Unit,
    onMove: (Float) -> Unit,
    onEnd: () -> Unit,
): Modifier {
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    val start by rememberUpdatedState(onStart)
    val move by rememberUpdatedState(onMove)
    val end by rememberUpdatedState(onEnd)
    return this
        .then(SharePointerInputElement)
        .pointerInput(interactions, direction) {
            detectHandleDrags(interactions, { start() }, { move(it * direction) }, { end() })
        }
}

/**
 * Follows one finger at a time. The handle reads each event before the pane does and consumes it once the finger
 * moves sideways, so the pane does not also take the drag as a reply swipe or a tap.
 */
private suspend fun PointerInputScope.detectHandleDrags(
    interactions: MutableInteractionSource,
    onStart: () -> Unit,
    onMove: (Float) -> Unit,
    onEnd: () -> Unit,
) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
    val pastSlop = awaitSidewaysSlop(down) ?: return@awaitEachGesture
    val drag = DragInteraction.Start()
    interactions.tryEmit(drag)
    onStart()
    try {
        onMove(pastSlop)
        do {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
            if (change != null) {
                onMove(change.positionChange().x)
                change.consume()
            }
        } while (change?.pressed == true)
    } finally {
        onEnd()
        interactions.tryEmit(DragInteraction.Stop(drag))
    }
}

/**
 * Waits until the finger of [down] has moved sideways past the touch slop and returns how far past it is. Returns
 * null when it lifts, scrolls up or down, or rests for a long press first, which all belong to the pane.
 */
private suspend fun AwaitPointerEventScope.awaitSidewaysSlop(down: PointerInputChange): Float? =
    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        val slop = viewConfiguration.touchSlop
        var pastSlop: Float? = null
        var waiting = true
        while (waiting) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
            val moved = change?.let { it.position - down.position }
            if (change == null || moved == null || !change.pressed) {
                waiting = false
            } else if (maxOf(abs(moved.x), abs(moved.y)) >= slop) {
                waiting = false
                if (abs(moved.x) > abs(moved.y)) {
                    change.consume()
                    pastSlop = moved.x - sign(moved.x) * slop
                }
            }
        }
        pastSlop
    }

/** Marks its layout as sharing touches with what lies under it. */
private data object SharePointerInputElement : ModifierNodeElement<SharePointerInputNode>() {
    /** Creates the node that shares the handle's touches. */
    override fun create() = SharePointerInputNode()

    /** Nothing to update, the node has no state. */
    override fun update(node: SharePointerInputNode) = Unit
}

/** Takes no input itself, [detectHandleDrags] and the hover icon beside it read the events. */
private class SharePointerInputNode :
    Modifier.Node(),
    PointerInputModifierNode {
    /** Ignores the event. */
    override fun onPointerEvent(
        pointerEvent: PointerEvent,
        pass: PointerEventPass,
        bounds: IntSize,
    ) = Unit

    /** Nothing to cancel, no gesture is tracked here. */
    override fun onCancelPointerInput() = Unit

    /** Shares every touch with the pane under the handle. */
    override fun sharePointerInputWithSiblings() = true
}
