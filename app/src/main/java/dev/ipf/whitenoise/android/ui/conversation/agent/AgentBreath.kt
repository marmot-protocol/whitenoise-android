package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.ui.settings.StillPulse
import dev.ipf.whitenoise.android.ui.settings.rememberTilePulse
import kotlinx.coroutines.delay

/**
 * The alpha of the agent mark on the composer's agent button: a calm breath while an agent [working], steady
 * otherwise. A turn that ends and another that starts moments later keeps one breath rather than stopping and
 * restarting it, and a breath that ends fades back to full instead of jumping, so the mark never flickers.
 */
@Composable
internal fun rememberAgentBreath(working: Boolean): State<Float> {
    var held by remember { mutableStateOf(working) }
    LaunchedEffect(working) {
        if (working) {
            held = true
        } else {
            delay(AGENT_BREATH_HOLD_MILLIS)
            held = false
        }
    }
    val blend by animateFloatAsState(
        targetValue = if (held) 1f else 0f,
        animationSpec = tween(AGENT_BREATH_FADE_MILLIS),
        label = "agent-breath-blend",
    )
    val pulse = if (held || blend > 0f) rememberTilePulse(AGENT_PULSE_MILLIS, FastOutSlowInEasing) else StillPulse
    return remember(pulse) { derivedStateOf { 1f - blend * (1f - pulse.value) } }
}

/** The working agent breathes slower than loading tiles; a fast pulse reads as agitation. */
private const val AGENT_PULSE_MILLIS = 2000
private const val AGENT_BREATH_HOLD_MILLIS = 1500L
private const val AGENT_BREATH_FADE_MILLIS = 400
