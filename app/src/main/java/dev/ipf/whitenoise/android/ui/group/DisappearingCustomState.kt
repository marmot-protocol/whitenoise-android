@file:Suppress("FunctionNaming") // Compose entry points.

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetState
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.PageEntryFade
import dev.ipf.whitenoise.android.ui.common.PageExitFade
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

/** The custom duration being edited: a value in one of [disappearingCustomUnits], read back as [secs]. */
@Stable
internal class DisappearingCustomState(
    initialSecs: Long,
) {
    private val start = disappearingCustomPickerStateForSeconds(initialSecs)
    var unitIndex by mutableIntStateOf(start.unitIndex)
    var value by mutableIntStateOf(start.value)
    val secs: Long get() = disappearingCustomSeconds(value, unitIndex)
}

/** A custom-duration editor seeded from [secs], reset whenever that changes. */
@Composable
internal fun rememberDisappearingCustomState(secs: Long) = remember(secs) { DisappearingCustomState(secs) }

/**
 * The custom-duration controls shared by the chat sheet's second page and the Settings default dialog: a big
 * readout, a slider with fine steps and plus/minus buttons, and the unit choices.
 */
@Composable
internal fun DisappearingCustomControls(state: DisappearingCustomState) {
    val units = disappearingCustomUnits
    val unitIndex = state.unitIndex
    val value = state.value
    val maxValue = units[unitIndex].max
    val columns = disappearingChipColumns()
    val motion = rememberSystemAnimationsEnabled()
    var scrubbing by remember(state) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        DisappearingCustomReadout(state.secs, animate = motion && !scrubbing)
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = {
                    scrubbing = false
                    state.value = (value - 1).coerceIn(1, maxValue)
                },
                enabled = value > 1,
                modifier = Modifier.testTag(DISAPPEARING_CUSTOM_DECREASE_TAG),
            ) {
                Icon(painterResource(R.drawable.ic_remove), stringResource(R.string.disappearing_custom_decrease))
            }
            Slider(
                value = value.coerceAtMost(maxValue).toFloat(),
                onValueChange = {
                    scrubbing = true
                    state.value = roundDisappearingSliderValue(it, maxValue)
                },
                onValueChangeFinished = { scrubbing = false },
                valueRange = 1f..maxValue.toFloat(),
                steps = (maxValue - 2).coerceAtLeast(0),
                modifier = Modifier.weight(1f).testTag(DISAPPEARING_CUSTOM_SLIDER_TAG),
            )
            IconButton(
                onClick = {
                    scrubbing = false
                    state.value = (value + 1).coerceAtMost(maxValue)
                },
                enabled = value < maxValue,
                modifier = Modifier.testTag(DISAPPEARING_CUSTOM_INCREASE_TAG),
            ) {
                Icon(painterResource(R.drawable.ic_add), stringResource(R.string.disappearing_custom_increase))
            }
        }
        DisappearingCustomUnitGrid(
            columns = columns,
            unitIndex = unitIndex,
            onSelectUnit = { index ->
                scrubbing = false
                state.unitIndex = index
                state.value = clampDisappearingCustomValue(value, index)
            },
        )
    }
}

@Composable
private fun DisappearingCustomUnitGrid(
    columns: Int,
    unitIndex: Int,
    onSelectUnit: (Int) -> Unit,
) {
    val units = disappearingCustomUnits
    Column(
        Modifier.selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        units.indices.chunked(columns).forEach { row ->
            ChipRow {
                row.forEach { index ->
                    DisappearingChip(
                        label = stringResource(units[index].labelRes),
                        selected = unitIndex == index,
                        onClick = { onSelectUnit(index) },
                        modifier = Modifier.weight(1f).testTag(disappearingUnitTag(index)),
                    )
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

internal fun roundDisappearingSliderValue(
    raw: Float,
    maxValue: Int,
): Int = raw.roundToInt().coerceIn(1, maxValue)

/** Show only the current value while dragging. A fresh transition after release starts at the final value. */
@Composable
private fun DisappearingCustomReadout(
    secs: Long,
    animate: Boolean,
) {
    if (!animate) {
        DisappearingReadoutLabel(secs)
        return
    }
    AnimatedContent(
        targetState = secs,
        transitionSpec = { disappearingReadoutTransition(up = targetState > initialState) },
        modifier = Modifier.fillMaxWidth(),
        label = "disappearing-custom-readout",
    ) { shownSecs ->
        DisappearingReadoutLabel(shownSecs)
    }
}

/** Share typography, spacing and the localized duration between a step and a drag. */
@Composable
private fun DisappearingReadoutLabel(secs: Long) {
    Text(
        disappearingMessagesLabel(secs),
        style = MaterialTheme.typography.headlineMedium,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(vertical = WhiteNoiseSpacing.Related),
    )
}

/** Roll the old and new labels in the direction of a discrete step or unit change. */
private fun AnimatedContentTransitionScope<*>.disappearingReadoutTransition(up: Boolean): ContentTransform {
    val enter =
        slideInVertically(SurfaceMotion.Open.spec()) { h -> if (up) h / 2 else -h / 2 } +
            fadeIn(PageEntryFade)
    val exit =
        slideOutVertically(SurfaceMotion.Close.spec()) { h -> if (up) -h / 2 else h / 2 } +
            fadeOut(PageExitFade)
    return (enter togetherWith exit).using(SizeTransform(clip = true) { _, _ -> SurfaceMotion.Open.spec() })
}

/** Hides the modal sheet while preserving cancellation when composition leaves. */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("SuspendFunSwallowedCancellation") // Rethrows real cancellation; absorbs gesture interrupts only.
internal suspend fun hideSheetSafely(sheetState: SheetState) {
    try {
        sheetState.hide()
    } catch (interrupted: CancellationException) {
        // A gesture can interrupt hide(); leaving composition cancels this job and must not apply.
        if (!currentCoroutineContext().isActive) throw interrupted
    }
}
