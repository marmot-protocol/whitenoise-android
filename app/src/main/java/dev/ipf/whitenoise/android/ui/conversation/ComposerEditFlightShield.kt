package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Block accidental taps until the real composer reaches its final position. The blur clears earlier.
 * The settle tail leaves the editor interactive.
 */
@Composable
internal fun rememberEditFlightShielding(
    flight: ComposerEditFlight,
    progress: AnimationState<Float, AnimationVector1D>,
): Boolean {
    val shielding by remember(flight) {
        derivedStateOf {
            flight.scrimColor.alpha > 0f && progress.value < 1f
        }
    }
    return shielding
}

/**
 * Consumes taps over the active edit scrim so rapid double-taps cannot fall through to transcript rows.
 * Attached only while [shielding]: Compose delivers a pointer to the topmost sibling it hits, so a handler
 * left on the full-screen overlay after landing would swallow taps during the keyboard settle tail.
 */
internal fun Modifier.editFlightTouchShield(
    key: Any,
    shielding: Boolean,
): Modifier =
    if (!shielding) {
        this
    } else {
        pointerInput(key) {
            awaitPointerEventScope {
                while (true) {
                    awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            }
        }
    }
