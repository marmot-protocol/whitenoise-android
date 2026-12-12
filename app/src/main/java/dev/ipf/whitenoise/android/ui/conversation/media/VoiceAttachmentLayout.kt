package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageMetrics
import dev.ipf.whitenoise.android.ui.theme.Typography

internal const val VOICE_CARD_TAG = "voice-attachment-card"
internal const val VOICE_TIME_TEXT_TAG = "voice-time-text"
internal const val VOICE_SPEED_PILL_TAG = "voice-speed-pill"

internal val VoiceSpeedPillHorizontalPadding = 8.dp
internal val VoiceSpeedPillVerticalPadding = 4.dp

internal enum class VoiceCardLayoutMode {
    SingleRow,
    TwoRow,
    ThreeRow,
}

@Immutable
internal data class VoiceLayoutMetrics(
    val actionSize: Int,
    val minSeekWidth: Int,
    val singleRowBaselineSeekMinWidth: Int,
    val hGap: Int,
    val vGap: Int,
    val fallbackWidth: Int,
    val worstTimeWidth: Int,
    val worstTimeHeight: Int,
    val worstSpeedWidth: Int,
    val worstSpeedHeight: Int,
    val effectiveTextScale: Float,
)

/** Chooses a deterministic voice-card layout from available width and worst-case typography metrics only. */
internal fun selectVoiceLayoutMode(
    availableWidth: Int,
    metrics: VoiceLayoutMetrics,
): VoiceCardLayoutMode {
    val requiredSingleRowSeek =
        if (metrics.effectiveTextScale > VOICE_SCALED_TEXT_THRESHOLD) {
            metrics.minSeekWidth
        } else {
            metrics.singleRowBaselineSeekMinWidth
        }
    val singleRowNeeded =
        metrics.actionSize +
            metrics.hGap * VOICE_SINGLE_ROW_GAPS +
            requiredSingleRowSeek +
            metrics.worstTimeWidth +
            metrics.worstSpeedWidth
    val twoRowFooterNeeded = metrics.worstTimeWidth + metrics.hGap + metrics.worstSpeedWidth
    val twoRowTrackFits = availableWidth >= metrics.actionSize + metrics.hGap + metrics.minSeekWidth
    return when {
        availableWidth >= singleRowNeeded -> VoiceCardLayoutMode.SingleRow
        twoRowTrackFits && availableWidth >= twoRowFooterNeeded -> VoiceCardLayoutMode.TwoRow
        else -> VoiceCardLayoutMode.ThreeRow
    }
}

/**
 * Lays out the voice-note action, seek track, time label, and optional speed pill with constant card height
 * across download, ready, paused, and playing phases so scroll anchors never jump when playback starts.
 */
@Suppress("FunctionNaming", "LongMethod")
@Composable
internal fun VoiceAttachmentLayout(
    timeStyle: TextStyle,
    speedStyle: TextStyle,
    action: @Composable (Modifier) -> Unit,
    seekTrack: @Composable (Modifier) -> Unit,
    timeLabel: @Composable (Modifier) -> Unit,
    speedControl: (@Composable (Modifier) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val metrics = rememberVoiceLayoutMetrics(timeStyle, speedStyle)
    Layout(
        modifier = modifier.semantics { isTraversalGroup = true },
        content = {
            action(Modifier.layoutId(SLOT_ACTION).semantics { traversalIndex = TRAVERSAL_INDEX_ACTION })
            seekTrack(Modifier.layoutId(SLOT_SEEK).semantics { traversalIndex = TRAVERSAL_INDEX_SEEK })
            timeLabel(Modifier.layoutId(SLOT_TIME).semantics { traversalIndex = TRAVERSAL_INDEX_TIME })
            speedControl?.invoke(Modifier.layoutId(SLOT_SPEED).semantics { traversalIndex = TRAVERSAL_INDEX_SPEED })
        },
    ) { measurables, constraints ->
        val availableWidth =
            if (constraints.hasBoundedWidth) {
                constraints.maxWidth
            } else {
                metrics.fallbackWidth
            }
        val mode = selectVoiceLayoutMode(availableWidth, metrics)
        val actionMeasurable = measurables.first { it.layoutId == SLOT_ACTION }
        val seekMeasurable = measurables.first { it.layoutId == SLOT_SEEK }
        val timeMeasurable = measurables.first { it.layoutId == SLOT_TIME }
        val speedMeasurable = measurables.firstOrNull { it.layoutId == SLOT_SPEED }

        val actionPlaceable = actionMeasurable.measure(Constraints.fixed(metrics.actionSize, metrics.actionSize))
        when (mode) {
            VoiceCardLayoutMode.SingleRow ->
                layoutSingleRow(
                    availableWidth = availableWidth,
                    metrics = metrics,
                    action = actionPlaceable,
                    seekMeasurable = seekMeasurable,
                    timeMeasurable = timeMeasurable,
                    speedMeasurable = speedMeasurable,
                )
            VoiceCardLayoutMode.TwoRow ->
                layoutTwoRow(
                    availableWidth = availableWidth,
                    metrics = metrics,
                    action = actionPlaceable,
                    seekMeasurable = seekMeasurable,
                    timeMeasurable = timeMeasurable,
                    speedMeasurable = speedMeasurable,
                )
            VoiceCardLayoutMode.ThreeRow ->
                layoutThreeRow(
                    availableWidth = availableWidth,
                    metrics = metrics,
                    action = actionPlaceable,
                    seekMeasurable = seekMeasurable,
                    timeMeasurable = timeMeasurable,
                    speedMeasurable = speedMeasurable,
                )
        }
    }
}

@Composable
private fun rememberVoiceLayoutMetrics(
    timeStyle: TextStyle,
    speedStyle: TextStyle,
): VoiceLayoutMetrics {
    val density = LocalDensity.current
    val minInteractiveSize = LocalMinimumInteractiveComponentSize.current
    val textMeasurer = rememberTextMeasurer()
    return remember(textMeasurer, density, minInteractiveSize, timeStyle, speedStyle) {
        with(density) {
            val minInteractivePx = minInteractiveSize.coerceAtLeast(0.dp).roundToPx()
            val worstTime =
                textMeasurer.measure(
                    text = VOICE_WORST_TIME_SAMPLE,
                    style = timeStyle,
                    softWrap = false,
                    maxLines = 1,
                )
            val worstSpeed =
                textMeasurer.measure(
                    text = VOICE_WORST_SPEED_SAMPLE,
                    style = speedStyle,
                    softWrap = false,
                    maxLines = 1,
                )
            val speedPadX = (VoiceSpeedPillHorizontalPadding * 2).roundToPx()
            val speedPadY = (VoiceSpeedPillVerticalPadding * 2).roundToPx()
            val fallbackWidth =
                (ConversationMessageMetrics.RichContentCanvasWidth - ConversationMessageMetrics.RichComponentInset * 2)
                    .roundToPx()
            val baselineTimeSp = Typography.labelMedium.fontSize.value
            val effectiveTextScale =
                if (timeStyle.fontSize.isSp && baselineTimeSp > 0f) {
                    (timeStyle.fontSize.value / baselineTimeSp) * fontScale
                } else {
                    fontScale
                }
            VoiceLayoutMetrics(
                actionSize = VoiceActionTargetSize.roundToPx(),
                minSeekWidth = VoiceSeekMinWidth.roundToPx(),
                singleRowBaselineSeekMinWidth = VoiceSingleRowBaselineSeekMinWidth.roundToPx(),
                hGap = VoiceControlHorizontalGap.roundToPx(),
                vGap = VoiceControlVerticalGap.roundToPx(),
                fallbackWidth = fallbackWidth,
                worstTimeWidth = worstTime.size.width,
                worstTimeHeight = worstTime.size.height,
                worstSpeedWidth = maxOf(worstSpeed.size.width + speedPadX, minInteractivePx),
                worstSpeedHeight = maxOf(worstSpeed.size.height + speedPadY, minInteractivePx),
                effectiveTextScale = effectiveTextScale,
            )
        }
    }
}

@Suppress("LongParameterList")
private fun MeasureScope.layoutSingleRow(
    availableWidth: Int,
    metrics: VoiceLayoutMetrics,
    action: Placeable,
    seekMeasurable: Measurable,
    timeMeasurable: Measurable,
    speedMeasurable: Measurable?,
) = run {
    val speed = speedMeasurable?.measure(Constraints(maxWidth = availableWidth))
    val gapCount = if (speed != null) VOICE_SINGLE_ROW_GAPS else VOICE_TWO_SLOT_GAPS
    val totalGaps = metrics.hGap * gapCount
    val speedWidth = speed?.width ?: 0
    val maxTimeWidth = (availableWidth - action.width - speedWidth - totalGaps).coerceAtLeast(0)
    val time = timeMeasurable.measure(Constraints(maxWidth = maxTimeWidth))
    val seekWidth = (availableWidth - action.width - time.width - speedWidth - totalGaps).coerceAtLeast(0)
    val seek = seekMeasurable.measure(Constraints.fixed(seekWidth, metrics.actionSize))
    val rowHeight = maxOf(metrics.actionSize, metrics.worstTimeHeight, metrics.worstSpeedHeight)
    layout(availableWidth, rowHeight) {
        var x = 0
        action.placeRelative(x, (rowHeight - action.height) / 2)
        x += action.width + metrics.hGap
        seek.placeRelative(x, (rowHeight - seek.height) / 2)
        x += seek.width + metrics.hGap
        time.placeRelative(x, (rowHeight - time.height) / 2)
        if (speed != null) {
            x += time.width + metrics.hGap
            speed.placeRelative(x, (rowHeight - speed.height) / 2)
        }
    }
}

@Suppress("LongParameterList")
private fun MeasureScope.layoutTwoRow(
    availableWidth: Int,
    metrics: VoiceLayoutMetrics,
    action: Placeable,
    seekMeasurable: Measurable,
    timeMeasurable: Measurable,
    speedMeasurable: Measurable?,
) = run {
    val seekWidth = (availableWidth - action.width - metrics.hGap).coerceAtLeast(0)
    val seek = seekMeasurable.measure(Constraints.fixed(seekWidth, metrics.actionSize))
    val speed = speedMeasurable?.measure(Constraints(maxWidth = availableWidth))
    val maxTimeWidth =
        if (speed != null) {
            (availableWidth - speed.width - metrics.hGap).coerceAtLeast(0)
        } else {
            availableWidth
        }
    val time = timeMeasurable.measure(Constraints(maxWidth = maxTimeWidth))
    val row1Height = metrics.actionSize
    val row2Height = maxOf(metrics.worstTimeHeight, metrics.worstSpeedHeight)
    val totalHeight = row1Height + metrics.vGap + row2Height
    layout(availableWidth, totalHeight) {
        action.placeRelative(0, (row1Height - action.height) / 2)
        seek.placeRelative(action.width + metrics.hGap, (row1Height - seek.height) / 2)
        val row2Top = row1Height + metrics.vGap
        time.placeRelative(0, row2Top + (row2Height - time.height) / 2)
        if (speed != null) {
            speed.placeRelative(
                (availableWidth - speed.width).coerceAtLeast(0),
                row2Top + (row2Height - speed.height) / 2,
            )
        }
    }
}

@Suppress("LongParameterList")
private fun MeasureScope.layoutThreeRow(
    availableWidth: Int,
    metrics: VoiceLayoutMetrics,
    action: Placeable,
    seekMeasurable: Measurable,
    timeMeasurable: Measurable,
    speedMeasurable: Measurable?,
) = run {
    val maxSpeedWidth = (availableWidth - action.width - metrics.hGap).coerceAtLeast(0)
    val speed = speedMeasurable?.measure(Constraints(maxWidth = maxSpeedWidth))
    val seek = seekMeasurable.measure(Constraints.fixed(availableWidth, metrics.actionSize))
    val time = timeMeasurable.measure(Constraints(maxWidth = availableWidth))
    val row1Height = maxOf(metrics.actionSize, metrics.worstSpeedHeight)
    val row2Height = metrics.actionSize
    val row3Height = metrics.worstTimeHeight
    val totalHeight = row1Height + metrics.vGap + row2Height + metrics.vGap + row3Height
    layout(availableWidth, totalHeight) {
        action.placeRelative(0, (row1Height - action.height) / 2)
        if (speed != null) {
            speed.placeRelative(
                (availableWidth - speed.width).coerceAtLeast(0),
                (row1Height - speed.height) / 2,
            )
        }
        val row2Top = row1Height + metrics.vGap
        seek.placeRelative(0, row2Top + (row2Height - seek.height) / 2)
        val row3Top = row2Top + row2Height + metrics.vGap
        time.placeRelative(0, row3Top + (row3Height - time.height) / 2)
    }
}

private const val SLOT_ACTION = "action"
private const val SLOT_SEEK = "seek"
private const val SLOT_TIME = "time"
private const val SLOT_SPEED = "speed"
private const val TRAVERSAL_INDEX_ACTION = 0f
private const val TRAVERSAL_INDEX_SEEK = 1f
private const val TRAVERSAL_INDEX_TIME = 2f
private const val TRAVERSAL_INDEX_SPEED = 3f

/** Supported constant-height single-line time bound used to reserve stable card height across phases. */
private const val VOICE_WORST_TIME_SAMPLE = "59:59 / 59:59"
private const val VOICE_WORST_SPEED_SAMPLE = "1.5×"
private const val VOICE_SCALED_TEXT_THRESHOLD = 1.01f
private const val VOICE_SINGLE_ROW_GAPS = 3
private const val VOICE_TWO_SLOT_GAPS = 2
private val VoiceActionTargetSize = 48.dp
private val VoiceSeekMinWidth = 48.dp
private val VoiceSingleRowBaselineSeekMinWidth = 4.dp
private val VoiceControlHorizontalGap = 8.dp
private val VoiceControlVerticalGap = 4.dp
private const val VOICE_SPEED_DOUBLE_THRESHOLD = 1.95f
private const val VOICE_SPEED_FAST_THRESHOLD = 1.45f

/** Formats a playback multiplier as the pill label, snapping to the three presets: 1×, 1.5× and 2×. */
internal fun voiceSpeedLabel(speed: Float): String =
    when {
        speed >= VOICE_SPEED_DOUBLE_THRESHOLD -> "2×"
        speed >= VOICE_SPEED_FAST_THRESHOLD -> "1.5×"
        else -> "1×"
    }

/**
 * Maps the pointer's horizontal position over this surface to a 0..1 fraction for as long as it is
 * pressed, mirroring coordinates when [mirrorRtl] matches an RTL progress indicator.
 */
internal fun Modifier.voiceSeekGesture(
    enabled: Boolean,
    widthPx: () -> Float,
    mirrorRtl: Boolean = false,
    onSeek: (Float) -> Unit,
): Modifier =
    if (!enabled) {
        this
    } else {
        pointerInput(mirrorRtl) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                val width = widthPx()
                if (width <= 0f) return@awaitEachGesture

                fun fractionFor(x: Float): Float {
                    val raw = (x / width).coerceIn(0f, 1f)
                    return if (mirrorRtl) 1f - raw else raw
                }
                onSeek(fractionFor(down.position.x))
                var tracking = true
                while (tracking) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null) {
                        tracking = false
                    } else {
                        change.consume()
                        onSeek(fractionFor(change.position.x))
                        tracking = !change.changedToUp() && change.pressed
                    }
                }
            }
        }
    }
