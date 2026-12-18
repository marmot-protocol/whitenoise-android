package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_CLOSE_MILLIS
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_OPEN_MILLIS
import dev.ipf.whitenoise.android.ui.common.AppMotionCloseEasing
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.common.pageInputGuard
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled

/** Static fallback ring alpha when the system removes animations. */
private const val VOICE_STATIC_RING_ALPHA = 0.4f

/** The review layer's opacity at which its actions start to accept taps, keys and accessibility focus. */
private const val VOICE_REVIEW_INPUT_ALPHA = 0.5f

// The timer and recording dot share the emoji shortcut's pixels. Give them the first part of the close tween.
private const val VOICE_CANCEL_HANDOFF = 0.4f

/** Leave enough time for several visible positions of the sliding strip before handing off to the toolbar. */
internal fun voiceCancelStripExit(progress: Float): Float = (progress / VOICE_CANCEL_HANDOFF).coerceIn(0f, 1f)

/** The input starts to fade back only once the strip is fully transparent. */
internal fun voiceCancelInputAlpha(progress: Float): Float {
    val fraction = (progress - VOICE_CANCEL_HANDOFF) / (1f - VOICE_CANCEL_HANDOFF)
    return fraction.coerceIn(0f, 1f)
}

/** The editor and its shortcuts share [inputAlpha]. The review occupies the same pixels. */
internal class VoiceInputLayers(
    val inputAlpha: State<Float>,
    val reviewModifier: Modifier = Modifier,
)

/**
 * A restored take can arrive over an already visible editor. Run the recording handoff backwards
 * on the pill's opening curve. A live strip owns its own fade, and an initially mounted review
 * already has a hidden editor. The review's actions accept input only once the layer is half visible.
 */
@Composable
internal fun rememberVoiceInputLayers(
    visible: Boolean,
    reviewing: Boolean,
    recordingAlpha: State<Float>?,
): VoiceInputLayers {
    val target = if (visible) 1f else 0f
    val progress =
        when {
            recordingAlpha != null -> recordingAlpha
            !rememberSystemAnimationsEnabled() -> rememberUpdatedState(target)
            else ->
                animateFloatAsState(
                    target,
                    voiceTween(open = visible || reviewing),
                    label = "composer input visibility",
                )
        }
    val layers =
        remember(progress, reviewing) {
            if (reviewing) {
                VoiceInputLayers(
                    derivedStateOf { voiceCancelInputAlpha(progress.value) },
                    Modifier.graphicsLayer { alpha = 1f - voiceCancelStripExit(progress.value) },
                )
            } else {
                VoiceInputLayers(progress)
            }
        }
    if (!reviewing) return layers
    // The review starts transparent over a visible editor, so Send and Discard take no input until it is seen.
    val reviewVisible =
        remember(progress) {
            derivedStateOf { 1f - voiceCancelStripExit(progress.value) >= VOICE_REVIEW_INPUT_ALPHA }
        }
    return VoiceInputLayers(layers.inputAlpha, layers.reviewModifier.pageInputGuard(reviewVisible.value))
}

/**
 * The voice flow's one tween: the app's open or close duration and curve, or a snap when the system removes
 * animations so every transition settles in its first frame.
 */
@Composable
internal fun <T> voiceTween(
    open: Boolean,
    easing: Easing = if (open) AppMotionOpenEasing else AppMotionCloseEasing,
): FiniteAnimationSpec<T> =
    if (rememberSystemAnimationsEnabled()) {
        tween(durationMillis = if (open) APP_MOTION_OPEN_MILLIS else APP_MOTION_CLOSE_MILLIS, easing = easing)
    } else {
        snap()
    }

/**
 * The indeterminate ring that marks a voice note that is sending or closing. Under "Remove animations" it is a
 * still ring, because an indeterminate indicator parked on one frame would read as a stuck fraction.
 */
@Composable
@Suppress("FunctionNaming")
internal fun VoiceSendingIndicator(
    size: Dp,
    strokeWidth: Dp,
    modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current,
) {
    if (rememberSystemAnimationsEnabled()) {
        CircularProgressIndicator(
            modifier = modifier.size(size),
            color = color,
            strokeWidth = strokeWidth,
        )
    } else {
        Canvas(modifier.size(size)) {
            val stroke = strokeWidth.toPx()
            drawCircle(
                color = color.copy(alpha = color.alpha * VOICE_STATIC_RING_ALPHA),
                radius = (this.size.minDimension - stroke) / 2f,
                style = Stroke(width = stroke),
            )
        }
    }
}

/** Rise of content that fades in, and of the lock pill as it appears. */
internal val VoiceEnterRise = 8.dp

/**
 * Runs once per call site from 0 to 1 on the open tween. It starts at 1 when the system removes animations, so the
 * first frame is already the settled one.
 */
@Composable
internal fun rememberVoiceEnterProgress(): State<Float> {
    val animate = rememberSystemAnimationsEnabled()
    val spec = voiceTween<Float>(open = true)
    val progress = remember { Animatable(if (animate) 0f else 1f) }
    LaunchedEffect(progress) { progress.animateTo(1f, spec) }
    return progress.asState()
}

/** Fades content in while it rises [rise] into place; [progress] is read in the draw layer only. */
internal fun Modifier.voiceEnterLayer(
    rise: Dp = VoiceEnterRise,
    progress: () -> Float,
): Modifier =
    graphicsLayer {
        val value = progress()
        alpha = value
        translationY = (1f - value) * rise.toPx()
    }

/**
 * Pairs with the review's own [voiceEnterLayer]: its actions take no input until that fade is half visible. A strip
 * hand-off leaves the outer layer opaque while this fade is still near zero.
 */
@Composable
internal fun Modifier.voiceEnterInputGuard(progress: () -> Float): Modifier {
    val latest = rememberUpdatedState(progress)
    val visible = remember { derivedStateOf { latest.value() >= VOICE_REVIEW_INPUT_ALPHA } }
    return pageInputGuard(visible.value)
}
