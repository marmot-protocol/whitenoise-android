package dev.ipf.whitenoise.android.ui.qr

import android.view.Surface
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints

internal val LocalProfileQrPopupRotation = compositionLocalOf { 0 }

/** Hold the last direction near horizontal, where gravity does not indicate who is reading the screen. */
internal data class FlipToShowQrOrientation(
    val inverted: Boolean,
    val displayRotation: Int,
) {
    val rotation: Int
        get() {
            val displayDegrees =
                when (displayRotation) {
                    Surface.ROTATION_90 -> QUARTER_TURN
                    Surface.ROTATION_180 -> HALF_TURN
                    Surface.ROTATION_270 -> FULL_TURN - QUARTER_TURN
                    else -> 0
                }
            val target = if (inverted) HALF_TURN else 0
            return (target - displayDegrees + FULL_TURN) % FULL_TURN
        }

    fun update(
        vertical: Float,
        displayRotation: Int,
    ): FlipToShowQrOrientation {
        val inverted =
            when {
                vertical <= -READABLE_VERTICAL_RATIO -> true
                vertical >= READABLE_VERTICAL_RATIO -> false
                else -> this.inverted
            }
        return if (inverted == this.inverted && displayRotation == this.displayRotation) {
            this
        } else {
            FlipToShowQrOrientation(inverted, displayRotation)
        }
    }

    private companion object {
        // A 75° reading pitch with 40° of wrist roll still has about 0.2 g along the phone's vertical axis.
        const val READABLE_VERTICAL_RATIO = 0.19f
    }
}

/** Transform the whole window content inside the physical system insets, including its touch targets. */
internal fun Modifier.orientFlipToShowQr(rotation: Int): Modifier {
    if (rotation == 0) return this
    return layout { measurable, constraints ->
        val sideways = rotation == QUARTER_TURN || rotation == FULL_TURN - QUARTER_TURN
        val contentConstraints =
            if (sideways) {
                Constraints(
                    minWidth = constraints.minHeight,
                    maxWidth = constraints.maxHeight,
                    minHeight = constraints.minWidth,
                    maxHeight = constraints.maxWidth,
                )
            } else {
                constraints
            }
        val content = measurable.measure(contentConstraints)
        val width = if (sideways) content.height else content.width
        val height = if (sideways) content.width else content.height
        layout(width, height) {
            val x = (width - content.width) / 2
            val y = (height - content.height) / 2
            content.placeWithLayer(x, y) { rotationZ = rotation.toFloat() }
        }
    }
}

private const val QUARTER_TURN = 90
private const val HALF_TURN = 180
private const val FULL_TURN = 360
