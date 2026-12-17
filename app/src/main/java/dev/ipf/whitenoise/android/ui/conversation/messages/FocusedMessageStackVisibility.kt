package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction
import dev.ipf.whitenoise.android.ui.common.interactionUsefulDraw
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditMotion
import kotlinx.coroutines.delay

private const val MENU_KEYBOARD_HIDE_TIMEOUT_MILLIS = 1_500L
private const val FOCUSED_CHROME_INITIAL_SCALE = 0.94f
private const val FOCUSED_CHROME_PIVOT_START = 0.15f
private const val FOCUSED_CHROME_PIVOT_END = 0.85f
private val EditChromePartingDistance = 10.dp

/** During Edit the host owns the returning keyboard. Keep the retained popup independent of its frames. */
@Composable
internal fun menuKeyboardVisible(lift: FocusedMessageLift): Boolean {
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val showing by remember(ime, density) {
        derivedStateOf(structuralEqualityPolicy()) { ime.getBottom(density) > 0 }
    }
    return !lift.handoffPending && !lift.handedOff && showing
}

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

/**
 * The popup can still show its previous frame when the activity advances. Ease the
 * departing controls toward the landing edges over their shorter fade, leaving the
 * bubble room to move in that interval without adding another animation clock.
 */
internal fun editChromeVerticalProgress(alpha: Float): Float = 1f - alpha * alpha

/**
 * Keep the fading controls outside both this popup preview and the projected edit bubble.
 * The approaching edge pushes its control away. The other control stays on its own side
 * of the preview so it cannot cross a bubble still drawing in the previous position.
 */
internal fun Rect.editChromeEdgeOffset(
    flight: Rect,
    mine: Boolean,
    aboveBubble: Boolean,
    layoutDirection: LayoutDirection,
    partingPx: Float,
): Offset {
    val alignRight = mine == (layoutDirection == LayoutDirection.Ltr)
    val dx = if (alignRight) flight.right - right else flight.left - left
    val dy =
        if (aboveBubble) {
            minOf(0f, flight.top - top) - partingPx
        } else {
            maxOf(0f, flight.bottom - bottom) + partingPx
        }
    return Offset(dx, dy)
}

/** Place the rail and action panel against the bubble in the window currently drawing it. */
@Composable
internal fun Modifier.focusedChromeMotion(
    lift: FocusedMessageLift,
    presence: State<Float>,
    mine: Boolean,
    aboveBubble: Boolean,
): Modifier {
    val direction = LocalLayoutDirection.current
    val editMotion = LocalComposerEditMotion.current
    return graphicsLayer {
        val handedOff = lift.handedOff
        val leaving = handedOff || lift.handoffPending
        val travelAlpha = if (leaving) editMotion?.popupChromeAlpha() ?: 0f else 1f
        val chromePresence =
            if (leaving) {
                minOf(travelAlpha, lift.editControlsAlpha.value)
            } else {
                presence.value.coerceIn(0f, 1f)
            }
        if (chromePresence <= 0f) {
            alpha = 0f
            return@graphicsLayer
        }
        val delta =
            if (handedOff) {
                val preview = lift.target
                val flight = editMotion?.popupFlightBounds(editChromeVerticalProgress(travelAlpha))
                if (preview == null || flight == null) {
                    alpha = 0f
                    return@graphicsLayer
                }
                val parting = (1f - travelAlpha) * EditChromePartingDistance.toPx()
                preview.editChromeEdgeOffset(flight, mine, aboveBubble, direction, parting)
            } else {
                // A pending edit fades its controls next to the retained preview. Reusing the
                // opacity as a return fraction would pull them back through the message.
                focusedChromeEdgeOffset(lift, lift.target, presence.value, mine, aboveBubble, direction)
            }
        alpha = chromePresence
        val scale = FOCUSED_CHROME_INITIAL_SCALE + (1f - FOCUSED_CHROME_INITIAL_SCALE) * chromePresence
        scaleX = scale
        scaleY = scale
        translationX = delta.x
        translationY = delta.y
        val pivotX =
            if (mine == (direction == LayoutDirection.Ltr)) {
                FOCUSED_CHROME_PIVOT_END
            } else {
                FOCUSED_CHROME_PIVOT_START
            }
        val pivotY = if (aboveBubble) 1f else 0f
        transformOrigin = TransformOrigin(pivotX, pivotY)
    }
}
