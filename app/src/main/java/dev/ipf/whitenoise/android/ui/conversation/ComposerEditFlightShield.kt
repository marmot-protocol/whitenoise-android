package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/**
 * True while [flight]'s handoff scrim is visible. Derived, so the overlay recomposes only when the scrim
 * appears or finishes fading, not on every flight frame.
 */
@Composable
internal fun rememberEditFlightShielding(
    flight: ComposerEditFlight,
    progress: Animatable<Float, AnimationVector1D>,
    chromeProgress: Animatable<Float, AnimationVector1D>,
): Boolean {
    val shielding by remember(flight) {
        derivedStateOf {
            flight.scrimColor.alpha > 0f && editBackdropPresence(progress.value, chromeProgress.value) > 0f
        }
    }
    return shielding
}

/**
 * Consumes taps over the active edit scrim so rapid double-taps cannot fall through to transcript rows.
 * Attached only while [shielding]: Compose delivers a pointer to the topmost sibling it hits, so a handler
 * left on the full-screen overlay after the scrim fades would swallow taps during the keyboard settle tail.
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
