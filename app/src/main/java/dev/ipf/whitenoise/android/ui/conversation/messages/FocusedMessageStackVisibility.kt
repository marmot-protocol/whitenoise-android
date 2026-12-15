package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction
import dev.ipf.whitenoise.android.ui.common.interactionUsefulDraw
import kotlinx.coroutines.delay

private const val MENU_KEYBOARD_HIDE_TIMEOUT_MILLIS = 1_500L
private const val FOCUSED_CHROME_INITIAL_SCALE = 0.94f
private const val FOCUSED_CHROME_PIVOT_START = 0.15f
private const val FOCUSED_CHROME_PIVOT_END = 0.85f
private val EditChromePartingDistance = 10.dp

/** A refused keyboard hide cannot strand an invisible, inaccessible menu. */
@Composable
internal fun focusedMessageImeDismissEffect(
    imeVisible: Boolean,
    onDismiss: () -> Unit,
) {
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(imeVisible) {
        if (imeVisible) {
            delay(MENU_KEYBOARD_HIDE_TIMEOUT_MILLIS)
            currentOnDismiss()
        }
    }
}

/** Hidden lifted content exposes neither accessibility actions nor pointer targets. */
internal fun Modifier.focusedStackInputGuard(visible: Boolean): Modifier =
    then(
        if (!visible) {
            Modifier.clearAndSetSemantics {}.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    }
                }
            }
        } else {
            Modifier
        },
    )

internal fun focusedStackDrawable(
    stackVisible: Boolean,
    lift: FocusedMessageLift,
): Boolean = (stackVisible || lift.handoffPending || lift.handedOff) && lift.ready

/**
 * Hides or reveals the lifted stack without changing its layout geometry. The stack's first visible draw is an open
 * `message_menu_open` interaction's useful frame; the stack lives in a popup window.
 */
@Composable
internal fun Modifier.focusedStackAlpha(
    visible: Boolean,
    lift: FocusedMessageLift,
): Modifier {
    val popupView = LocalView.current
    return interactionUsefulDraw(PerformanceInteraction.MESSAGE_MENU_OPEN, enabled = visible, popupWindow = true)
        .graphicsLayer { alpha = if (visible) 1f else 0f }
        .drawWithContent {
            drawContent()
            if (visible && !lift.motionStarted) lift.firstFrame.drawn(popupView)
        }
}

/** Keeps non-media text and poll previews at their transcript width so lines never widen or reflow on lift. */
internal fun focusedPreviewMaxWidth(
    liftSource: FocusedMessageSource?,
    initialWidthPx: Int,
    lockSourceWidth: Boolean,
    density: Density,
    railWidth: Dp,
): Dp {
    val widthPx = liftSource?.naturalWidthPx?.takeIf { it > 0 } ?: initialWidthPx
    return if (lockSourceWidth && widthPx > 0) {
        minOf(with(density) { widthPx.toDp() }, railWidth)
    } else {
        railWidth
    }
}

/**
 * Computes the screen-space delta between the live lifting/compacting bubble's visible edge and its
 * resting [destination] edge so reaction rail and action panel travel as one unified unit with the bubble.
 */
@Suppress("LongParameterList")
internal fun focusedChromeEdgeOffset(
    lift: FocusedMessageLift,
    destination: Rect?,
    presence: Float,
    mine: Boolean,
    aboveBubble: Boolean,
    layoutDirection: LayoutDirection = LayoutDirection.Ltr,
): Offset {
    if (destination == null || !lift.ready) return Offset.Zero
    val frame = lift.frame(destination, presence.coerceIn(0f, 1f))
    val liveTop = maxOf(frame.bounds.top, frame.clip.top)
    val liveBottom = minOf(frame.bounds.bottom, frame.clip.bottom)
    val liveLeft = maxOf(frame.bounds.left, frame.clip.left)
    val liveRight = minOf(frame.bounds.right, frame.clip.right)
    val alignRight = mine == (layoutDirection == LayoutDirection.Ltr)
    val dx = if (alignRight) liveRight - destination.right else liveLeft - destination.left
    val dy = if (aboveBubble) liveTop - destination.top else liveBottom - destination.bottom
    return Offset(dx, dy)
}

/** Emerges the reaction rail and action panel locked to the travelling bubble on one unified motion. */
internal fun Modifier.focusedChromeMotion(
    lift: FocusedMessageLift,
    presence: State<Float>,
    mine: Boolean,
    aboveBubble: Boolean,
    layoutDirection: LayoutDirection,
    editHandoffProgress: () -> Float = { 1f },
): Modifier =
    graphicsLayer {
        val p = presence.value.coerceIn(0f, 1f)
        val handedOff = lift.handedOff
        val chromePresence = editChromeAlpha(p, handedOff, editHandoffProgress())
        val delta =
            if (handedOff) {
                val parting = (1f - chromePresence) * EditChromePartingDistance.toPx()
                Offset(0f, if (aboveBubble) -parting else parting)
            } else {
                focusedChromeEdgeOffset(lift, lift.target, p, mine, aboveBubble, layoutDirection)
            }
        alpha = chromePresence
        val scale = FOCUSED_CHROME_INITIAL_SCALE + (1f - FOCUSED_CHROME_INITIAL_SCALE) * chromePresence
        scaleX = scale
        scaleY = scale
        translationX = delta.x
        translationY = delta.y
        val pivotX =
            if (mine == (layoutDirection == LayoutDirection.Ltr)) {
                FOCUSED_CHROME_PIVOT_END
            } else {
                FOCUSED_CHROME_PIVOT_START
            }
        val pivotY = if (aboveBubble) 1f else 0f
        transformOrigin = TransformOrigin(pivotX, pivotY)
    }
