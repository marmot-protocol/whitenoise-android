package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** How far the strip slides as it arrives from the microphone or leaves toward the cancel side. */
private const val HALF_TURN_DEGREES = 180f
private const val VOICE_PULSE_MAX_SCALE = 1.6f
private const val VOICE_PULSE_MILLIS = 700
private val VoiceStripSlide = 12.dp
private val VoiceStatusDotSize = 12.dp

/** The armed trash grows by this factor so the cancel target reads before release. */
private const val VOICE_TRASH_ARMED_SCALE = 1.2f

/** The hint and lock glyph use this alpha so the timer stays the strongest element. */
private const val VOICE_HINT_ALPHA = 0.7f

/** Frozen status rendered while a cancelled strip exits so the timer and cancel tint never snap back. */
private data class RecordingStripStatusSnapshot(
    val showTrash: Boolean,
    val canceling: Boolean,
    val timing: String,
    val nearLimit: Boolean,
)

private class RecordingStripStatusMemory {
    var snapshot: RecordingStripStatusSnapshot? = null
}

/**
 * The recording strip drawn over the composer pill: status on the leading side, the gesture hint trailing.
 * Its content follows the finger toward cancel. The shared [motion] keeps the toolbar clear of its slide and fade.
 * A [settled] (locked) take sits in the pill without a panel; the slot passes it so the look holds while closing.
 */
@Composable
@Suppress("FunctionNaming")
internal fun RecordingStripLeading(
    controller: VoiceRecordingController,
    modifier: Modifier = Modifier,
    motion: VoiceStripMotion? = null,
    slideOnExit: Boolean = true,
    settled: Boolean = controller.locked || controller.isPaused,
) {
    val entry = motion?.stripEntry ?: rememberVoiceEnterProgress()
    val translation = rememberStripTranslation(controller)
    Box(
        modifier =
            modifier
                .graphicsLayer {
                    val enter = entry.value
                    val exit = motion?.exit?.value ?: 0f
                    val leaving = if (slideOnExit) voiceCancelStripExit(exit) else exit
                    val cancelDir = controller.hold.cancelDirection
                    val micSide = -cancelDir
                    val exitSlide = if (slideOnExit) leaving * cancelDir else 0f
                    alpha = enter * (1f - leaving)
                    translationX = ((1f - enter) * micSide + exitSlide) * VoiceStripSlide.toPx()
                }.clip(RoundedCornerShape(Radii.xl))
                // A locked or paused take sits in the pill beside its actions; a separate panel would end in a seam.
                .background(
                    if (settled) {
                        Color.Transparent
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                )
                // Pause is a full target, so it ends flush and keeps the actions' pitch to the trash beside it.
                .padding(
                    start = Dimens.spaceMd,
                    end = if (settled) 0.dp else Dimens.spaceMd,
                    top = Dimens.spaceSm,
                    bottom = Dimens.spaceSm,
                ),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { translationX = translation() },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            RecordingStripStatus(controller)
            RecordingStripMiddle()
            RecordingStripTrailing(controller)
        }
    }
}

/**
 * Lock and release clear the controller's drag in the same event. Keep the last drawn position for this strip
 * so a diagonal swipe can settle from there, including if Stop interrupts the lock. Cancel slides out from there.
 */
@Composable
internal fun rememberStripTranslation(controller: VoiceRecordingController): () -> Float {
    val tracking = controller.isRecording && !controller.locked
    val settling = controller.locked || controller.isClosing
    val motion = rememberSystemAnimationsEnabled()
    // Spend half the side padding on the drag so the armed trash and timer clear the rounded clip.
    val travel = with(LocalDensity.current) { Dimens.spaceMd.toPx() / 2f }
    val lastDrawn = remember(controller) { floatArrayOf(0f) }
    val settle = remember(controller, tracking) { Animatable(if (tracking) 0f else lastDrawn[0]) }
    val spec = voiceTween<Float>(open = false, easing = AppMotionOpenEasing)
    LaunchedEffect(settle, settling) {
        if (!tracking && settling && settle.value != 0f) settle.animateTo(0f, spec)
    }
    return {
        when {
            tracking -> {
                if (controller.isRecording && !controller.locked) {
                    lastDrawn[0] = controller.hold.cancelDirection * controller.hold.cancelProgress * travel
                }
                lastDrawn[0]
            }
            motion -> settle.value
            else -> 0f
        }
    }
}

@Composable
private fun rememberRecordingStripStatus(controller: VoiceRecordingController): RecordingStripStatusSnapshot {
    val memory = remember(controller) { RecordingStripStatusMemory() }
    val nearLimit =
        remember(controller) { androidx.compose.runtime.derivedStateOf { controller.isNearLimit } }.value
    val displayedMs =
        remember(controller) {
            androidx.compose.runtime.derivedStateOf {
                if (controller.isNearLimit) {
                    ((controller.remainingMs + 999L) / 1000L) * 1000L
                } else {
                    (controller.elapsedMs / 1000L) * 1000L
                }
            }
        }.value
    val liveSnapshot =
        RecordingStripStatusSnapshot(
            showTrash = controller.isRecording && !controller.locked && !controller.isPaused,
            canceling = controller.isRecording && controller.hold.willCancel,
            timing = formatRecordingDuration(displayedMs),
            nearLimit = nearLimit,
        )
    val active = controller.isRecording || controller.isClosing
    val status = if (active) liveSnapshot else memory.snapshot ?: liveSnapshot
    SideEffect {
        if (active) memory.snapshot = liveSnapshot
    }
    return status
}

/** The cancel glyph while a hold can still be cancelled, the recording dot, and the elapsed or remaining time. */
@Composable
@Suppress("FunctionNaming")
private fun RecordingStripStatus(controller: VoiceRecordingController) {
    val cancelTint = MaterialTheme.colorScheme.error
    val status = rememberRecordingStripStatus(controller)
    val timerLabel = stringResource(R.string.voice_recording_stops_in, status.timing)
    val trashFadeSpec = voiceTween<Float>(open = false, easing = AppMotionOpenEasing)
    val trashSizeSpec = voiceTween<IntSize>(open = false, easing = AppMotionOpenEasing)
    Row(verticalAlignment = Alignment.CenterVertically) {
        // Delete appears on the first locked frame. Shrink the empty space so the timer can still glide.
        AnimatedVisibility(
            visible = status.showTrash,
            enter = fadeIn(trashFadeSpec) + expandHorizontally(trashSizeSpec),
            exit = shrinkHorizontally(trashSizeSpec),
        ) {
            val slot = Modifier.padding(end = WhiteNoiseSpacing.Related).size(24.dp)
            if (status.showTrash) {
                RecordingStripTrash(armed = status.canceling, modifier = slot)
            } else {
                Spacer(slot)
            }
        }
        RecordingStripDot(controller)
    }
    Text(
        status.timing,
        style = MaterialTheme.typography.labelLarge,
        color = if (status.canceling || status.nearLimit) cancelTint else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            if (status.nearLimit) Modifier.clearAndSetSemantics { contentDescription = timerLabel } else Modifier,
    )
    if (controller.isRecording && controller.locked && !status.nearLimit) {
        Icon(
            painterResource(R.drawable.ic_lock),
            contentDescription = stringResource(R.string.voice_message_locked),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = VOICE_HINT_ALPHA),
            modifier = Modifier.size(16.dp),
        )
    }
}

/** The cancel target: it grows and turns to the error colour once release would discard the take. */
@Composable
@Suppress("FunctionNaming")
private fun RecordingStripTrash(
    armed: Boolean,
    modifier: Modifier,
) {
    val animate = rememberSystemAnimationsEnabled()
    val tint by animateColorAsState(
        targetValue = if (armed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = voiceTween(open = false, easing = AppMotionOpenEasing),
        label = "voice-trash-tint",
    )
    val scale by animateFloatAsState(
        targetValue = if (armed && animate) VOICE_TRASH_ARMED_SCALE else 1f,
        animationSpec = voiceTween(open = false, easing = AppMotionOpenEasing),
        label = "voice-trash-scale",
    )
    Icon(
        painterResource(R.drawable.ic_delete),
        contentDescription = null,
        tint = tint,
        modifier =
            modifier
                .testTag("composer.voice.trash")
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                },
    )
}

/** Pulses while capturing, eases back to rest while paused and becomes a small ring while the encoder closes. */
@Composable
@Suppress("FunctionNaming")
private fun RecordingStripDot(controller: VoiceRecordingController) {
    val paused = controller.isPaused
    val closing = !controller.isRecording && controller.isClosing
    val pulseScale = rememberRecordingPulse(pulsing = controller.isRecording && !paused)
    val dotColor by animateColorAsState(
        targetValue = if (paused) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
        animationSpec = voiceTween(open = false),
        label = "voice-dot-color",
    )
    Crossfade(targetState = closing, animationSpec = voiceTween(open = false), label = "voice-dot-closing") {
        Box(Modifier.size(VoiceStatusDotSize), contentAlignment = Alignment.Center) {
            if (it) {
                // The take is stopped and the encoder is closing it; review opens next.
                VoiceSendingIndicator(
                    size = VoiceStatusDotSize,
                    strokeWidth = 2.dp,
                    modifier = Modifier.testTag("composer.voice.closing"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Box(
                    Modifier
                        .size(VoiceStatusDotSize)
                        .graphicsLayer {
                            val scale = pulseScale.value
                            scaleX = scale
                            scaleY = scale
                        }.clip(CircleShape)
                        .background(dotColor),
                )
            }
        }
    }
}

/** The space between the timer and the trailing controls. */
@Composable
@Suppress("FunctionNaming")
private fun RowScope.RecordingStripMiddle() {
    Spacer(Modifier.weight(1f))
}

/** What the trailing side of the strip offers in each recording state. */
private enum class StripTrailing { Hint, Controls, None }

/** The release hint while holding, lock and Pause once locked, Resume while paused, and nothing while closing. */
@Composable
@Suppress("FunctionNaming")
private fun RecordingStripTrailing(controller: VoiceRecordingController) {
    val nearLimit = remember(controller) { androidx.compose.runtime.derivedStateOf { controller.isNearLimit } }.value
    val mode =
        when {
            !controller.isRecording -> StripTrailing.None
            controller.isPaused || controller.locked -> StripTrailing.Controls
            nearLimit -> StripTrailing.None
            else -> StripTrailing.Hint
        }
    val fadeSpec = voiceTween<Float>(open = false)
    val sizeSpec = voiceTween<IntSize>(open = false)
    AnimatedContent(
        targetState = mode,
        contentAlignment = Alignment.CenterEnd,
        transitionSpec = {
            (fadeIn(fadeSpec) togetherWith fadeOut(fadeSpec))
                .using(SizeTransform(clip = false) { _, _ -> sizeSpec })
        },
        label = "voice-strip-trailing",
    ) { target ->
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            when (target) {
                StripTrailing.Hint -> RecordingStripHint(controller)
                StripTrailing.Controls -> RecordingStripLockedControls(controller)
                StripTrailing.None -> Unit
            }
        }
    }
}

/** Freeze the drag hint on release, but clear it immediately when Pause takes its place. */
internal class RecordingHintOpacity {
    private var last = 1f

    /** A quick stop after locking must not restore the hint while its exit is still running. */
    fun read(controller: VoiceRecordingController): Float {
        if (controller.isRecording) {
            last = if (controller.locked || controller.isPaused) 0f else 1f - controller.hold.cancelProgress
        }
        return last
    }
}

/** The cancel hint fades as the finger slides toward the cancel threshold. */
@Composable
@Suppress("FunctionNaming")
private fun RecordingStripHint(controller: VoiceRecordingController) {
    val hint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = VOICE_HINT_ALPHA)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // AnimatedContent keeps the hint for its fade. Resetting the gesture must not make it flash back on.
    val opacity = remember(controller) { RecordingHintOpacity() }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        modifier =
            Modifier.graphicsLayer {
                alpha = opacity.read(controller)
            },
    ) {
        Icon(
            painterResource(R.drawable.ic_arrow_back),
            contentDescription = null,
            tint = hint,
            modifier =
                Modifier.size(16.dp).graphicsLayer {
                    // The arrow mirrors with the layout; turn it when the cancel side is the other one.
                    val pointsLeft = !rtl
                    val cancelLeft = controller.hold.cancelDirection < 0f
                    rotationZ = if (pointsLeft == cancelLeft) 0f else HALF_TURN_DEGREES
                },
        )
        Text(
            stringResource(R.string.voice_message_slide_to_cancel),
            style = MaterialTheme.typography.labelSmall,
            color = hint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A locked take: the Pause control at full target size. Stop and trash sit on the trailing row. */
@Composable
@Suppress("FunctionNaming")
private fun RecordingStripLockedControls(controller: VoiceRecordingController) {
    val paused = controller.isPaused
    IconButton(
        onClick = { if (paused) controller.resume() else controller.pauseCapture() },
        modifier = Modifier.testTag(if (paused) "composer.voice.resume" else "composer.voice.pause"),
    ) {
        Icon(
            painterResource(if (paused) R.drawable.ic_play_arrow else R.drawable.ic_pause),
            contentDescription =
                stringResource(if (paused) R.string.voice_recording_resume else R.string.voice_recording_pause),
            tint = if (paused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
    }
}

/** Pulses while [pulsing], stops ticking and smoothly eases back to 1f when paused or stopped. */
@Composable
private fun rememberRecordingPulse(pulsing: Boolean): State<Float> {
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val scale = remember { Animatable(1f) }
    val settleSpec = voiceTween<Float>(open = false, easing = AppMotionOpenEasing)
    LaunchedEffect(pulsing, animationsEnabled) {
        if (!pulsing || !animationsEnabled) {
            if (scale.value != 1f) {
                if (animationsEnabled) scale.animateTo(1f, settleSpec) else scale.snapTo(1f)
            }
            return@LaunchedEffect
        }
        scale.animateTo(
            targetValue = VOICE_PULSE_MAX_SCALE,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = VOICE_PULSE_MILLIS, easing = LinearEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
        )
    }
    return scale.asState()
}
