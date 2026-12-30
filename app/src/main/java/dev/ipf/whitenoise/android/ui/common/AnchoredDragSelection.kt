@file:Suppress("MatchingDeclarationName") // Shared drag-selection primitives intentionally live together.

package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.indexOfLastPressed
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.PinnableContainer
import dev.ipf.whitenoise.android.ui.keyboard.MouseButtonChords
import dev.ipf.whitenoise.android.ui.keyboard.currentHardwareShortcutRouter
import kotlin.math.abs

/** A visible lazy-list item expressed in the list's local coordinate space. */
internal data class DragSelectionVisibleItem<T>(
    val key: T,
    val start: Float,
    val end: Float,
)

private data class SecondaryClickAction(
    val accepts: () -> Boolean,
    val onClick: () -> Unit,
    val mouseButtonChords: MouseButtonChords?,
)

/** Shares the row's native primary hold with child controls on the same pointer path. */
internal class MousePrimaryHold {
    var press: MouseButtonChords.Press? = null
    val interrupted: Boolean get() = press?.interrupted == true
}

/**
 * Select the inclusive anchor-to-endpoint interval without toggling rows as the
 * pointer crosses them. Items that are not in [eligibleIds] remain holes in the
 * visual interval and are skipped from the result.
 */
internal fun <T> anchoredDragSelection(
    orderedIds: List<T>,
    eligibleIds: Set<T>,
    anchorId: T,
    endpointId: T,
): Set<T> {
    val anchorIndex = orderedIds.indexOf(anchorId)
    val endpointIndex = orderedIds.indexOf(endpointId)
    if (anchorIndex < 0 || endpointIndex < 0 || anchorId !in eligibleIds) return emptySet()
    val range = minOf(anchorIndex, endpointIndex)..maxOf(anchorIndex, endpointIndex)
    return range.mapNotNullTo(linkedSetOf()) { index ->
        orderedIds[index].takeIf(eligibleIds::contains)
    }
}

/** The row under [pointerY], or the nearest visible row while dragging at an edge. */
internal fun <T> dragSelectionEndpoint(
    visibleItems: List<DragSelectionVisibleItem<T>>,
    pointerY: Float,
): T? =
    visibleItems
        .firstOrNull { pointerY >= it.start && pointerY <= it.end }
        ?.key
        ?: visibleItems
            .minByOrNull { item ->
                abs(pointerY - ((item.start + item.end) / 2f))
            }?.key

/** Maps a window pointer to the bottom-origin offsets reported by a reversed lazy list. */
internal fun <T> reverseLazyListDragSelectionEndpoint(
    visibleItems: List<DragSelectionVisibleItem<T>>,
    pointerWindowY: Float,
    viewportWindowTop: Float,
    viewportHeight: Int,
): T? =
    dragSelectionEndpoint(
        visibleItems = visibleItems,
        pointerY = viewportHeight - (pointerWindowY - viewportWindowTop),
    )

/**
 * A bounded per-frame auto-scroll delta. The speed ramps toward the viewport
 * edge so a small overshoot remains controllable while a deliberate edge hold
 * continues traversing the list.
 */
internal fun dragSelectionAutoScrollDelta(
    pointerY: Float,
    viewportStart: Float,
    viewportEnd: Float,
    edgeThreshold: Float,
    maxStep: Float,
): Float {
    if (viewportEnd <= viewportStart || edgeThreshold <= 0f || maxStep <= 0f) return 0f
    val band = edgeThreshold.coerceAtMost((viewportEnd - viewportStart) / 2f)
    val upperEdge = viewportStart + band
    val lowerEdge = viewportEnd - band
    return when {
        pointerY < upperEdge -> {
            val strength = ((upperEdge - pointerY) / band).coerceIn(0f, 1f)
            -maxStep * strength
        }
        pointerY > lowerEdge -> {
            val strength = ((pointerY - lowerEdge) / band).coerceIn(0f, 1f)
            maxStep * strength
        }
        else -> 0f
    }
}

/**
 * Preserve ordinary taps and pre-timeout scrolling, then resolve a completed
 * hold as either a stationary long press or a vertical range-selection drag.
 * Movement before the timeout remains available to scrolling and sibling
 * gestures such as swipe-to-reply. After the hold wins, this detector owns the
 * pointer through release.
 *
 * [enabled] gates new holds only. The pointer node itself is always installed so a
 * selection-driven recomposition cannot detach it, and with it cancel, an active hold.
 *
 * [acceptsInput], when given, is watched without a recomposition. While it is false no hold starts, and turning
 * false cancels a running one.
 * [onSecondaryClick] lets an enabled row handle secondary mouse clicks before child tap handlers.
 * [acceptsSecondaryClick] checks whether that row may open actions at both ends of a secondary press.
 * [mousePrimaryHold] lets descendants check for chords even when they own the hold.
 */

@Composable
@Suppress(
    "CyclomaticComplexMethod",
    "LongMethod",
    "LoopWithTooManyJumpStatements",
) // Keeping the pointer lifecycle in one state machine makes terminal delivery auditable.
internal fun Modifier.longPressOrVerticalDrag(
    enabled: Boolean = true,
    acceptsInput: (() -> Boolean)? = null,
    onLongPressStart: (Offset) -> Unit = {},
    onLongPressRelease: (Offset) -> Unit,
    onDragStart: (Offset) -> Unit,
    onDrag: (Offset) -> Boolean,
    onDragEnd: () -> Unit,
    onGestureCancel: () -> Unit,
    onSecondaryClick: (() -> Unit)? = null,
    acceptsSecondaryClick: () -> Boolean = { true },
    mousePrimaryHold: MousePrimaryHold? = null,
): Modifier {
    val currentEnabled = rememberUpdatedState(enabled)
    val currentLongPressStart by rememberUpdatedState(onLongPressStart)
    val currentLongPressRelease by rememberUpdatedState(onLongPressRelease)
    val currentDragStart by rememberUpdatedState(onDragStart)
    val currentDrag by rememberUpdatedState(onDrag)
    val currentDragEnd by rememberUpdatedState(onDragEnd)
    val currentGestureCancel by rememberUpdatedState(onGestureCancel)
    val currentSecondaryClick = rememberSecondaryClickAction(onSecondaryClick, acceptsSecondaryClick)
    val pinnableContainer = LocalPinnableContainer.current
    return pointerInputWhile(acceptsInput, pinnableContainer) {
        awaitEachGesture {
            val heldPointer = awaitHeldPointer(currentEnabled, acceptsInput, currentSecondaryClick, mousePrimaryHold)
            val (down, longPress) = heldPointer ?: return@awaitEachGesture
            longPress.consume()
            val origin = longPress.position
            var displacement = Offset.Zero
            var dragging = false
            var rangeActivated = false
            var horizontalGestureWon = false
            var terminalCallbackDelivered = false
            var pinnedHandle: PinnableContainer.PinnedHandle? = null

            try {
                // Lazy lists normally dispose rows after they leave the
                // viewport. Pin the originating row for the gesture so edge
                // auto-scroll cannot orphan the pointer before release.
                pinnedHandle = pinnableContainer?.pin()
                currentLongPressStart(origin)

                while (true) {
                    // Consume the won hold before a descendant ListItem sees its release.
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                    // An event can arrive before the refusal has cancelled this detector. It ends the same way.
                    if (acceptsInput?.invoke() == false) {
                        change?.consume()
                        break
                    }
                    // Compose cancellation synthesizes a consumed up. It must never commit a range.
                    if (change == null || change.isConsumed) {
                        terminalCallbackDelivered = true
                        currentGestureCancel()
                        break
                    }
                    // Both positions are expressed in the current local coordinates.
                    // Their delta excludes movement of this row during IME/layout changes;
                    // comparing against the saved local origin would mistake that for a drag.
                    displacement += change.position - change.previousPosition
                    if (!dragging && !horizontalGestureWon) {
                        val verticalDistance = abs(displacement.y)
                        val horizontalDistance = abs(displacement.x)
                        when {
                            verticalDistance > viewConfiguration.touchSlop &&
                                verticalDistance >= horizontalDistance -> {
                                dragging = true
                                currentDragStart(change.position - displacement)
                                rangeActivated = currentDrag(change.position)
                            }
                            horizontalDistance > viewConfiguration.touchSlop &&
                                horizontalDistance > verticalDistance -> {
                                horizontalGestureWon = true
                            }
                        }
                    } else if (dragging) {
                        rangeActivated = currentDrag(change.position) || rangeActivated
                    }

                    // The hold has won. Consume every remaining change,
                    // including the final up, so a stationary long press cannot
                    // fall through to a parent/child clickable on release.
                    change.consume()
                    if (change.changedToUpIgnoreConsumed()) {
                        terminalCallbackDelivered = true
                        when {
                            dragging && rangeActivated -> currentDragEnd()
                            dragging -> {
                                currentGestureCancel()
                                currentLongPressRelease(origin)
                            }
                            horizontalGestureWon -> currentGestureCancel()
                            else -> currentLongPressRelease(origin)
                        }
                        break
                    }
                    if (!change.pressed) {
                        terminalCallbackDelivered = true
                        currentGestureCancel()
                        break
                    }
                }
            } finally {
                try {
                    // Detachment, navigation, or a dataset replacement can
                    // cancel pointerInput without an up event. Always retire
                    // screen-owned drag and auto-scroll state in that case.
                    if (dragging && !terminalCallbackDelivered) currentGestureCancel()
                } finally {
                    pinnedHandle?.release()
                }
            }
        }
    }
}

/** Supplies the current secondary action and its native input observer only to opted-in rows. */
@Composable
private fun rememberSecondaryClickAction(
    onClick: (() -> Unit)?,
    accepts: () -> Boolean,
): State<SecondaryClickAction?> {
    val action = onClick?.let { SecondaryClickAction(accepts, it, currentHardwareShortcutRouter()?.mouseButtonChords) }
    return rememberUpdatedState(action)
}

/** Routes secondary mouse presses separately, then preserves the ordinary hold path for primary input. */
private suspend fun AwaitPointerEventScope.awaitHeldPointer(
    enabled: State<Boolean>,
    acceptsInput: (() -> Boolean)?,
    secondaryClick: State<SecondaryClickAction?>,
    mousePrimaryHold: MousePrimaryHold?,
): Pair<PointerInputChange, PointerInputChange>? {
    val action = secondaryClick.value
    val down =
        awaitFirstDown(
            requireUnconsumed = false,
            pass = if (action != null) PointerEventPass.Initial else PointerEventPass.Main,
        )
    val mouseButtons = action?.mouseButtonChords?.takeIf { down.type == PointerType.Mouse }
    if (action != null && currentEvent.isSecondaryMousePress(down)) {
        handleSecondaryClick(down, enabled, acceptsInput, secondaryClick)
        return null
    }
    val trackedPress =
        currentEvent.motionEvent?.takeIf { currentEvent.buttons.isPrimaryPressed }?.let { mouseButtons?.begin(it) }
    mousePrimaryHold?.press = trackedPress
    try {
        // Give children the same first chance to handle a primary press or touch.
        if (action != null) awaitPointerEvent(PointerEventPass.Main)
        val longPress = if (enabled.value) awaitLongPressOrCancellation(down.id) else null
        // Availability can change during the timeout; only a won hold keeps ownership.
        val wonHold =
            longPress?.takeIf { trackedPress?.interrupted != true && enabled.value && acceptsInput?.invoke() != false }
        if (wonHold != null) return down to wonHold
        if (mousePrimaryHold != null && trackedPress != null) {
            // A child may still be waiting for its own long-press timeout after the row yields.
            while (currentEvent.changes.any { it.id == down.id && it.pressed }) {
                awaitPointerEvent(PointerEventPass.Final)
            }
        }
        return null
    } finally {
        mousePrimaryHold?.press = null
        mouseButtons?.finish(trackedPress)
    }
}

/** Claims an available secondary stream and rechecks the current action before opening it. */
private suspend fun AwaitPointerEventScope.handleSecondaryClick(
    down: PointerInputChange,
    enabled: State<Boolean>,
    acceptsInput: (() -> Boolean)?,
    action: State<SecondaryClickAction?>,
) {
    if (down.isConsumed || !enabled.value || acceptsInput?.invoke() == false) return
    val acceptedAtPress = !currentEvent.hasOtherMouseButton() && action.value?.accepts?.invoke() == true
    val mouseButtonChords = action.value?.mouseButtonChords
    val trackedPress = currentEvent.motionEvent?.let { mouseButtonChords?.begin(it) }
    val clicked =
        try {
            consumeSecondaryClick(down)
        } finally {
            mouseButtonChords?.finish(trackedPress)
        }
    if (!clicked || !acceptedAtPress || trackedPress?.interrupted == true) return
    if (!enabled.value || acceptsInput?.invoke() == false) return
    action.value?.let { if (it.accepts()) it.onClick() }
}

/** Recognizes a mouse or touchpad press with the secondary button down. */
internal fun PointerEvent.isSecondaryMousePress(change: PointerInputChange): Boolean =
    change.type == PointerType.Mouse &&
        buttons.isSecondaryPressed

/** Index 1 is secondary. Any primary, wheel, back or forward button conflicts with it. */
private fun PointerEvent.hasOtherMouseButton(): Boolean = buttons.isPrimaryPressed || buttons.indexOfLastPressed() > 1

/** Keeps a secondary stream away from child gestures and returns true for a completed click. */
private suspend fun AwaitPointerEventScope.consumeSecondaryClick(down: PointerInputChange): Boolean {
    down.consume()
    var canceled = false
    var displacement = Offset.Zero
    var change: PointerInputChange
    do {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        change = event.changes.firstOrNull { it.id == down.id } ?: return false
        // Both positions use the current row coordinates, even if the row moved since the press.
        displacement += change.position - change.previousPosition
        val movedTooFar = displacement.getDistance() > viewConfiguration.touchSlop
        val outside = change.isOutOfBounds(size, extendedTouchPadding)
        val interrupted = change.isConsumed || event.hasOtherMouseButton()
        if (interrupted || outside || movedTooFar) canceled = true
        // Keep the entire stream away from swipe, link and media tap handlers, even after a drag cancels the click.
        change.consume()
    } while (change.pressed)
    return !canceled && change.changedToUpIgnoreConsumed()
}
