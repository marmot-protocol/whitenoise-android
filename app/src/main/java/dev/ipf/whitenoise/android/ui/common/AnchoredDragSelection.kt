@file:Suppress("MatchingDeclarationName") // Shared drag-selection primitives intentionally live together.

package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.PinnableContainer
import kotlin.math.abs

/** A visible lazy-list item expressed in the list's local coordinate space. */
internal data class DragSelectionVisibleItem<T>(
    val key: T,
    val start: Float,
    val end: Float,
)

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
): Modifier {
    val currentEnabled by rememberUpdatedState(enabled)
    val currentLongPressStart by rememberUpdatedState(onLongPressStart)
    val currentLongPressRelease by rememberUpdatedState(onLongPressRelease)
    val currentDragStart by rememberUpdatedState(onDragStart)
    val currentDrag by rememberUpdatedState(onDrag)
    val currentDragEnd by rememberUpdatedState(onDragEnd)
    val currentGestureCancel by rememberUpdatedState(onGestureCancel)
    val pinnableContainer = LocalPinnableContainer.current
    return pointerInputWhile(acceptsInput, pinnableContainer) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!currentEnabled) return@awaitEachGesture
            val longPress = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            // Availability can change during the timeout; only a won hold keeps ownership.
            if (!currentEnabled || acceptsInput?.invoke() == false) return@awaitEachGesture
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
