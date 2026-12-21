package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.SwipeAction
import dev.ipf.whitenoise.android.state.SwipeBinding
import dev.ipf.whitenoise.android.state.SwipePreferenceState
import dev.ipf.whitenoise.android.ui.settings.actionTitle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val UNARMED_REGRAB_PROGRESS_CAP = 0.75f

/** Test tag for the reply glyph revealed behind a swiped bubble. */
internal fun messageReplySwipeGlyphTestTag(messageIdHex: String): String = "message-reply-swipe-glyph:$messageIdHex"

/**
 * Drag bookkeeping for swipe-to-reply on one bubble. It owns the raw drag
 * distance, the armed flag, the arming pulse and the sampled bounds the glyph
 * is positioned from, so the bubble composable only has to feed it deltas.
 */
@Stable
internal class MessageReplySwipeState(
    private val scope: CoroutineScope,
    private val haptics: HapticFeedback,
    private val thresholdPx: Float,
    private val maximumPx: Float,
) {
    private var rawDistance = 0f
    private var dragging = false
    private var lastDirection = 0
    private var visualSeedRaw = 0f
    private var gestureOrigin = 0f
    private var armed by mutableStateOf(false)
    private var armedProgressCeiling by mutableFloatStateOf(1f)
    private var settleJob: Job? = null
    private var pulseJob: Job? = null

    /** One-shot scale bump played the moment the drag arms the reply. */
    val pulse = Animatable(1f)

    /** Latest row placement. A plain field: placement runs every scroll frame and nothing observes it. */
    var rowCoordinates: LayoutCoordinates? = null

    /** Latest bubble placement, kept for the same reason as [rowCoordinates]. */
    var bubbleCoordinates: LayoutCoordinates? = null

    /** Row bounds in root frozen when the drag leaves rest, so a drag cannot chase itself. */
    var rowBoundsInRoot: Rect? = null
        private set

    /** Bubble bounds in root frozen when the drag leaves rest. */
    var bubbleBoundsInRoot: Rect? = null
        private set

    /** Distance the bubble actually travels, rubber-banded past the threshold and animated directly on settle. */
    var displayedDistance: Float by mutableFloatStateOf(0f)
        private set

    /** True while nothing is dragged or settling, which is when bounds are resampled. */
    val atRest: Boolean get() = displayedDistance == 0f

    /** Reads both placements once, at drag start; a detached placement keeps the previous sample. */
    private fun sampleBoundsAtRest() {
        rowCoordinates?.takeIf { it.isAttached }?.let { rowBoundsInRoot = it.boundsInRoot() }
        bubbleCoordinates?.takeIf { it.isAttached }?.let { bubbleBoundsInRoot = it.boundsInRoot() }
    }

    /** Glyph reveal progress, saturating at 1 only once the drag is armed (or while settling). */
    val progress: Float get() = minOf(replySwipeProgress(displayedDistance, thresholdPx), armedProgressCeiling)

    /**
     * Records a new raw drag [distance]. Crossing the threshold upward arms the
     * reply once, with a haptic tick and the arming pulse; falling back below it
     * disarms silently and eases the pulse back to rest.
     */
    fun dragTo(
        distance: Float,
        direction: Int = 1,
    ) {
        val cancelledSettle = settleJob != null
        settleJob?.cancel()
        settleJob = null
        val next = distance.coerceAtLeast(0f)
        if (atRest && next > 0f) sampleBoundsAtRest()
        if (!dragging) {
            dragging = true
            val canSeed = displayedDistance > 0f && (lastDirection == 0 || lastDirection == direction)
            if (canSeed) {
                visualSeedRaw = inverseResistedReplySwipeDistance(displayedDistance, thresholdPx, maximumPx)
                gestureOrigin = next
            } else {
                visualSeedRaw = 0f
                gestureOrigin = 0f
            }
            lastDirection = direction
        }
        rawDistance = next
        val visualRaw = (visualSeedRaw + (next - gestureOrigin)).coerceAtLeast(0f)
        displayedDistance = resistedReplySwipeDistance(visualRaw, thresholdPx, maximumPx)
        val nowArmed = rawDistance >= thresholdPx
        armedProgressCeiling = unarmedProgressCeiling(nowArmed)
        if (nowArmed == armed) {
            if (cancelledSettle && !nowArmed && pulse.value != 1f) {
                pulseJob?.cancel()
                pulseJob = scope.launch { restPulse() }
            }
            return
        }
        armed = nowArmed
        if (nowArmed) haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
        // The pulse runs on its own job so a later drag delta cannot cancel it
        // halfway and strand the glyph at an intermediate scale.
        pulseJob?.cancel()
        pulseJob = scope.launch { if (nowArmed) playArmingPulse() else restPulse() }
    }

    /** Fires [onReply] when the drag ended armed, then springs the bubble home. */
    fun release(onReply: () -> Unit) {
        val shouldReply = armed
        armed = false
        if (shouldReply) onReply()
        settle()
    }

    /** Abandons the drag without replying and springs the bubble home. */
    fun cancel() {
        armed = false
        settle()
    }

    /** Caps seeded re-grab glyph progress strictly below ready until a fresh drag crosses [thresholdPx]. */
    private fun unarmedProgressCeiling(nowArmed: Boolean): Float =
        if (nowArmed || visualSeedRaw <= 0f || thresholdPx <= 0f) {
            1f
        } else {
            val rawFraction = (rawDistance / thresholdPx).coerceIn(0f, 1f)
            UNARMED_REGRAB_PROGRESS_CAP + (1f - UNARMED_REGRAB_PROGRESS_CAP) * rawFraction
        }

    private fun settle() {
        dragging = false
        visualSeedRaw = 0f
        gestureOrigin = 0f
        armedProgressCeiling = 1f
        pulseJob?.cancel()
        pulseJob = null
        settleJob?.cancel()
        settleJob =
            scope.launch {
                coroutineScope {
                    launch { restPulse() }
                    launch { springBack() }
                }
            }
    }

    private suspend fun playArmingPulse() {
        pulse.animateTo(
            targetValue = MessageReplySwipeMetrics.ICON_PULSE_SCALE,
            animationSpec = tween(durationMillis = MessageReplySwipeMetrics.PULSE_DURATION_MILLIS),
        )
        pulse.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = MessageReplySwipeMetrics.PULSE_DURATION_MILLIS),
        )
    }

    private suspend fun restPulse() {
        if (pulse.value != 1f) {
            pulse.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = MessageReplySwipeMetrics.PULSE_DURATION_MILLIS),
            )
        }
    }

    private suspend fun springBack() {
        val start = displayedDistance
        if (start > 0f) {
            Animatable(start).animateTo(
                targetValue = 0f,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            ) { displayedDistance = value.coerceAtLeast(0f) }
        }
        displayedDistance = 0f
        rawDistance = 0f
        lastDirection = 0
    }
}

/** Records the row placement; bounds are read from it only when a drag starts. */
internal fun Modifier.swipeRow(state: MessageReplySwipeState) = onPlaced { state.rowCoordinates = it }

/** Records the bubble placement before the swipe offset, so a sample never includes the drag. */
internal fun Modifier.swipeBubble(state: MessageReplySwipeState) = onPlaced { state.bubbleCoordinates = it }

/** Checks forwardability at horizontal intent, once per gesture, so vertical scroll never projects a payload. */
@Composable
internal fun rememberForwardSwipeRecognition(
    swipeOwner: Any,
    left: SwipeAction,
    right: SwipeAction,
    forward: MessageBubbleForwardAvailability,
): (Int) -> Boolean {
    val rememberedEligibility = remember(swipeOwner) { arrayOfNulls<Boolean>(1) }
    val latest =
        rememberUpdatedState<(Int) -> Boolean> { direction ->
            if (direction == 0) {
                rememberedEligibility[0] = null
                true
            } else if ((if (direction < 0) left else right) == SwipeAction.Forward) {
                rememberedEligibility[0] ?: (forward.resolvePayload() != null).also { rememberedEligibility[0] = it }
            } else {
                true
            }
        }
    return remember { { direction -> latest.value(direction) } }
}

/** Remembers one [MessageReplySwipeState] per message, resolving the thresholds in pixels. */
@Composable
internal fun rememberMessageReplySwipeState(
    messageIdHex: String,
    owner: Any? = messageIdHex,
): MessageReplySwipeState {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val thresholdPx = with(density) { MessageReplySwipeMetrics.Threshold.toPx() }
    val maximumPx = with(density) { MessageReplySwipeMetrics.Maximum.toPx() }
    return remember(messageIdHex, owner, thresholdPx, maximumPx) {
        MessageReplySwipeState(
            scope = scope,
            haptics = haptics,
            thresholdPx = thresholdPx,
            maximumPx = maximumPx,
        )
    }
}

/**
 * Draws the reply arrow the swiped bubble uncovers. It sits at the bubble's
 * leading edge, vertically centred on the bubble, fading and growing with the
 * drag and bumping once when the reply arms.
 */
@Composable
@Suppress("FunctionNaming") // Compose UI entry points use PascalCase.
internal fun BoxScope.MessageReplySwipeGlyph(
    state: MessageReplySwipeState,
    messageIdHex: String,
    physicalDirection: Int = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1,
    action: SwipeAction = SwipeAction.Reply,
) {
    val visible by remember(state) { derivedStateOf { state.displayedDistance > 0f } }
    // Nothing is drawn at rest, so return before reading bounds that move with every list and entrance frame.
    if (!visible) return
    val rowBounds = state.rowBoundsInRoot
    val bubbleBounds = state.bubbleBoundsInRoot
    if (rowBounds == null || bubbleBounds == null) return
    val layoutDirection = LocalLayoutDirection.current
    val directionMultiplier = physicalDirection.toFloat()
    val density = LocalDensity.current
    val travelPx = with(density) { MessageReplySwipeMetrics.IconTravel.toPx() }
    val targetSizePx = with(density) { MessageReplySwipeMetrics.IconTargetSize.toPx() }
    val leadingOffset =
        if (physicalDirection > 0) {
            bubbleBounds.left - rowBounds.left
        } else {
            bubbleBounds.right - rowBounds.left - targetSizePx
        }
    val topOffset = bubbleBounds.center.y - rowBounds.top - (targetSizePx / 2f)
    Box(
        modifier =
            Modifier
                .align(if (layoutDirection == LayoutDirection.Ltr) Alignment.TopStart else Alignment.TopEnd)
                .absoluteOffset { IntOffset(leadingOffset.roundToInt(), topOffset.roundToInt()) }
                .size(MessageReplySwipeMetrics.IconTargetSize)
                .graphicsLayer {
                    val progress = state.progress
                    val scale = replySwipeIconScale(progress) * state.pulse.value
                    alpha = replySwipeIconAlpha(progress)
                    translationX = travelPx * progress * directionMultiplier
                    scaleX = scale
                    scaleY = scale
                }.testTag(messageReplySwipeGlyphTestTag(messageIdHex)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter =
                painterResource(
                    when (action) {
                        SwipeAction.Forward -> R.drawable.ic_forward
                        SwipeAction.React -> R.drawable.ic_emoji_smileys
                        else -> R.drawable.ic_reply_swipe
                    },
                ),
            contentDescription = actionTitle(action),
            modifier = Modifier.size(MessageReplySwipeMetrics.IconSize),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Resolves both physical directions without letting a disabled command claim a swipe or display a cue. */
internal fun availableMessageSwipes(
    settings: SwipePreferenceState,
    rtl: Boolean,
    swipeUnavailable: Boolean,
    actionsReadOnly: Boolean,
    localActionsRestricted: Boolean,
): Pair<SwipeAction, SwipeAction> {
    fun available(binding: SwipeBinding): SwipeAction {
        val action = settings.resolved(binding, rtl)
        val restricted = if (action == SwipeAction.Forward) localActionsRestricted else actionsReadOnly
        return if (swipeUnavailable || restricted) SwipeAction.Off else action
    }
    return available(SwipeBinding.MessageLeft) to available(SwipeBinding.MessageRight)
}
