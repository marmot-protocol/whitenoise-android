package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.shapedPressFeedback
import dev.ipf.whitenoise.android.ui.common.shapedTouchTarget
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

private const val UNREAD_PULL_TRACKING_RESISTANCE = 0.8f
private const val UNREAD_PULL_EXTRA_RESISTANCE = 0.7f
private const val UNREAD_PULL_RETURN_STIFFNESS = 500f
private const val UNREAD_PILL_DISMISS_EPSILON = 0.5f
private const val UNREAD_PULL_INVERSE_MARGIN = 0.01f
private val DEFAULT_UNREAD_PILL_HEIGHT = 48.dp

/** Tracks an active unread-pull drag and seeds visual offset from a mid-spring re-grab. */
@Stable
private class UnreadPullDragState {
    var dragging by mutableStateOf(false)
        private set
    var releaseGeneration by mutableIntStateOf(0)
        private set
    private var seedProgress = 0f
    private var originProgress = 0f

    /** Advances an active unread-pull drag, seeding from any live return-spring offset on first touch. */
    fun step(
        distance: Float,
        currentOffset: Float,
        restOffset: Float,
        threshold: Float,
    ): Float {
        if (!dragging) {
            dragging = true
            val liveDisplacement = (currentOffset - restOffset).coerceAtLeast(0f)
            if (liveDisplacement > 0f) {
                seedProgress = inverseUnreadPullDisplacement(liveDisplacement, threshold)
                originProgress = distance
            } else {
                seedProgress = 0f
                originProgress = 0f
            }
        }
        val visualProgress = (seedProgress + (distance - originProgress)).coerceAtLeast(0f)
        return restOffset + unreadPullDisplacement(visualProgress, threshold)
    }

    /** Finishes an active drag and advances [releaseGeneration] so the return spring restarts. */
    fun end() {
        if (!dragging) return
        dragging = false
        seedProgress = 0f
        originProgress = 0f
        releaseGeneration++
    }

    /** Resets pull-drag state immediately when switching folder/search scope without tearing down the list. */
    suspend fun reset(
        offset: Animatable<Float, *>,
        restOffset: Float,
    ) {
        dragging = false
        seedProgress = 0f
        originProgress = 0f
        if (offset.value != restOffset) offset.snapTo(restOffset)
    }

    /** Routes one pull-gesture distance sample to either snapped drag offset or release settle. */
    fun onDistance(
        distance: Float,
        offset: Animatable<Float, *>,
        restOffset: Float,
        threshold: Float,
        scope: kotlinx.coroutines.CoroutineScope,
    ) {
        if (distance > 0f) {
            val target = step(distance, offset.value, restOffset, threshold)
            scope.launch(start = CoroutineStart.UNDISPATCHED) { offset.snapTo(target) }
        } else {
            end()
        }
    }
}

/** The pointer viewport stays stationary while the body follows the resisted pull. */
@Composable
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
internal fun ChatListUnreadPullSurface(
    unreadOnly: Boolean,
    actionsAvailable: Boolean,
    gestureEnabled: Boolean,
    atTop: () -> Boolean,
    onUnreadOnlyChange: (Boolean) -> Unit,
    resetKey: Any? = null,
    status: @Composable () -> Unit = {},
    content: @Composable BoxScope.() -> Unit,
) {
    val density = LocalDensity.current
    val threshold = with(density) { 72.dp.toPx() }
    val defaultPillHeight = with(density) { DEFAULT_UNREAD_PILL_HEIGHT.toPx() }
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val active = unreadOnly && actionsAvailable
    var measuredPillHeight by remember { mutableFloatStateOf(0f) }
    val effectivePillHeight = if (measuredPillHeight > 0f) measuredPillHeight else defaultPillHeight
    val restOffset = if (active) effectivePillHeight else 0f
    val drag = remember { UnreadPullDragState() }
    val offset = remember { Animatable(restOffset) }
    var pillShown by remember { mutableStateOf(active) }
    LaunchedEffect(resetKey) {
        pillShown = active
        drag.reset(offset, restOffset)
    }
    LaunchedEffect(drag.dragging, restOffset, drag.releaseGeneration) {
        if (!drag.dragging) {
            offset.animateTo(restOffset, spring(dampingRatio = 1f, stiffness = UNREAD_PULL_RETURN_STIFFNESS))
        }
    }
    val pillExiting by remember(offset) { derivedStateOf { offset.value > UNREAD_PILL_DISMISS_EPSILON } }
    val showPill = active || (pillShown && pillExiting)
    SideEffect { pillShown = showPill }
    val bodyLabel = stringResource(R.string.chats)
    val actionLabel = stringResource(if (unreadOnly) R.string.pull_unread_show_all else R.string.pull_unread_only)
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .clipToBounds()
            .testTag("chats.unread_surface")
            .semantics {
                if (actionsAvailable) {
                    contentDescription = bodyLabel
                    customActions =
                        listOf(
                            CustomAccessibilityAction(actionLabel) {
                                onUnreadOnlyChange(!unreadOnly)
                                true
                            },
                        )
                }
            }.chatListUnreadPull(
                enabled = gestureEnabled,
                atTop = atTop,
                thresholdPx = threshold,
                scopeKey = unreadOnly,
                onDistance = { drag.onDistance(it, offset, restOffset, threshold, scope) },
                onThreshold = { haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) },
                onActivate = { onUnreadOnlyChange(!unreadOnly) },
            ),
    ) {
        // One offset controls the resting pill space and the drag, avoiding an insertion jump.
        Box(
            Modifier
                .fillMaxSize()
                .layout { measurable, constraints ->
                    val rest = if (active) effectivePillHeight.toInt() else 0
                    val child =
                        measurable.measure(
                            constraints.copy(
                                minHeight = 0,
                                maxHeight = (constraints.maxHeight - rest).coerceAtLeast(0),
                            ),
                        )
                    layout(constraints.maxWidth, constraints.maxHeight) { child.place(0, 0) }
                }.graphicsLayer { translationY = offset.value.coerceAtLeast(0f) },
            content = content,
        )
        if (showPill) {
            Box(Modifier.testTag("chats.unread_filter_header")) {
                UnreadFilterPillHeader(
                    active = active,
                    actionLabel = actionLabel,
                    effectivePillHeight = effectivePillHeight,
                    offset = { offset.value },
                    onHeightMeasured = { measuredPillHeight = it },
                    onClear = { onUnreadOnlyChange(false) },
                    status = status,
                )
            }
        }
    }
}

@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun UnreadFilterPillHeader(
    active: Boolean,
    actionLabel: String,
    effectivePillHeight: Float,
    offset: () -> Float,
    onHeightMeasured: (Float) -> Unit,
    onClear: () -> Unit,
    status: @Composable () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .onSizeChanged { onHeightMeasured(it.height.toFloat()) }
            .graphicsLayer {
                val current = offset()
                alpha = if (effectivePillHeight > 0f) (current / effectivePillHeight).coerceIn(0f, 1f) else 1f
                translationY = (current - effectivePillHeight).coerceAtMost(0f)
            }.then(if (active) Modifier else Modifier.clearAndSetSemantics {}),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val press = remember { MutableInteractionSource() }
        Box(
            Modifier
                .padding(horizontal = 16.dp)
                .then(if (active) Modifier.testTag("chats.unread_filter") else Modifier)
                .shapedTouchTarget(
                    press,
                    enabled = active,
                    onClickLabel = actionLabel,
                    onClick = onClear,
                ).padding(vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier
                    // The outline is drawn outside the highlight's clip, so it keeps its full width.
                    .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), CircleShape)
                    .shapedPressFeedback(press, CircleShape)
                    .heightIn(min = 32.dp)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.pull_unread_filtered),
                    Modifier.weight(1f, fill = false),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(
                    "×",
                    Modifier.padding(start = 8.dp).clearAndSetSemantics { },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        status()
    }
}

/** Bounded resistance; threshold recognition always uses the original finger distance. */
internal fun unreadPullDisplacement(
    progress: Float,
    threshold: Float,
): Float {
    val distance = progress.coerceAtLeast(0f) * threshold
    if (distance <= threshold) return distance * UNREAD_PULL_TRACKING_RESISTANCE
    val extra = distance - threshold
    return threshold * UNREAD_PULL_TRACKING_RESISTANCE +
        threshold * UNREAD_PULL_EXTRA_RESISTANCE * extra / (threshold + extra)
}

/** Inverse of [unreadPullDisplacement] so re-grabbing mid-return-spring preserves live displacement. */
internal fun inverseUnreadPullDisplacement(
    displacement: Float,
    threshold: Float,
): Float {
    val linearCap = threshold * UNREAD_PULL_TRACKING_RESISTANCE
    return when {
        displacement <= 0f || threshold <= 0f -> 0f
        displacement <= linearCap -> displacement / linearCap
        else -> {
            val extraCap = threshold * UNREAD_PULL_EXTRA_RESISTANCE
            val maxExcess = (extraCap - UNREAD_PULL_INVERSE_MARGIN).coerceAtLeast(0f)
            val excess = (displacement - linearCap).coerceAtMost(maxExcess)
            val remaining = (extraCap - excess).coerceAtLeast(UNREAD_PULL_INVERSE_MARGIN)
            1f + excess / remaining
        }
    }
}
