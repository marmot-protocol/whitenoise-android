package dev.ipf.whitenoise.android.ui.group

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.annotation.PluralsRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.offset
import androidx.compose.ui.util.lerp
import androidx.compose.ui.window.DialogWindowProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ChoiceDialogDefaults
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogChoiceRow
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * The account's default disappearing timer in Settings. It is a short, familiar Settings list, so it is the radio
 * choice dialog from docs/ui-patterns.md, not the chat's sheet: Off and every preset are radio rows, a tap applies
 * the duration and closes, and Cancel or Back keeps the current default. Custom swaps the rows for the shared
 * custom-duration controls in the same dialog, where Set applies and Back (the button or system Back) returns to the
 * list, so no second dialog opens. [onDismiss] follows every close, picked or not, so the owner can open it again.
 * New chats take the default, so nothing already sent changes and no consequence warning is needed.
 */
@Suppress("FunctionNaming", "LongMethod")
@Composable
internal fun DefaultDisappearingTimerDialog(
    currentSecs: Long,
    explainer: String,
    onDismiss: () -> Unit,
    onPick: (Long) -> Unit,
) {
    var custom by rememberSaveable(currentSecs) { mutableStateOf(false) }
    // Keyed on the Custom page too, so Back discards the draft and the next open starts from the saved timer (#4349).
    val customState =
        remember(currentSecs, custom) {
            DisappearingCustomState(currentSecs.takeIf { it > 0L } ?: DEFAULT_CUSTOM_START_SECS)
        }
    val isCustom = currentSecs !in disappearingPresetSecs

    /** Applies a changed duration, then always releases the dialog's owner, even when nothing changed. */
    fun pickAndClose(secs: Long) {
        if (secs != currentSecs) onPick(secs)
        onDismiss()
    }
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        // While Custom is open, Back returns to the rows instead of closing the dialog.
        dismissEnabled = { !custom },
        modifier = Modifier.testTag(DEFAULT_DISAPPEARING_DIALOG_TAG),
        title = {
            Text(stringResource(if (custom) R.string.disappearing_custom else R.string.disappearing_messages))
        },
        text = {
            Column(
                Modifier.fillMaxWidth().defaultTimerViewport(custom),
                verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            ) {
                if (custom) {
                    BackHandler { custom = false }
                    DisappearingOfflineNotice()
                    Column(Modifier.testTag(DISAPPEARING_CUSTOM_PAGE_TAG)) { DisappearingCustomControls(customState) }
                } else {
                    DefaultDisappearingIntro(explainer)
                    Column(Modifier.fillMaxWidth().selectableGroup()) {
                        (listOf(0L) + disappearingGridSecs).forEach { secs ->
                            WhiteNoiseDialogChoiceRow(
                                title =
                                    if (secs == 0L) {
                                        stringResource(R.string.disappearing_off)
                                    } else {
                                        disappearingMessagesLabel(secs)
                                    },
                                selected = currentSecs == secs,
                                onClick = { close { pickAndClose(secs) } },
                                enabled = acceptsInput,
                                modifier = Modifier.testTag(disappearingPresetTag(secs)),
                            )
                        }
                        WhiteNoiseDialogChoiceRow(
                            title =
                                if (isCustom) {
                                    disappearingMessagesLabel(currentSecs)
                                } else {
                                    stringResource(R.string.disappearing_custom)
                                },
                            subtitle = if (isCustom) stringResource(R.string.disappearing_custom) else null,
                            selected = isCustom,
                            onClick = { custom = true },
                            enabled = acceptsInput,
                            modifier = Modifier.testTag(DISAPPEARING_CUSTOM_ACTION_TAG),
                        )
                    }
                    // Below the rows so every choice, Custom included, stays on screen without scrolling.
                    DisappearingOfflineNotice()
                }
            }
        },
        confirmButton = {
            if (custom) {
                TextButton(
                    onClick = { close { pickAndClose(customState.secs) } },
                    enabled = acceptsInput,
                    modifier = Modifier.testTag(DISAPPEARING_CUSTOM_SET_TAG),
                ) { Text(stringResource(R.string.disappearing_set)) }
            } else {
                TextButton(onClick = dismiss, enabled = acceptsInput) { Text(stringResource(R.string.cancel)) }
            }
        },
        dismissButton =
            if (custom) {
                {
                    TextButton(onClick = { custom = false }, enabled = acceptsInput) {
                        Text(stringResource(R.string.back))
                    }
                }
            } else {
                null
            },
    )
}

/**
 * Resize the scroll viewport so the title and actions stay outside the clip. This dialog owns its window.
 * On Android 14 and newer, let each height change recenter immediately without a second platform animation.
 */
@Composable
private fun Modifier.defaultTimerViewport(custom: Boolean): Modifier {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && window != null) {
        LaunchedEffect(window) {
            window.attributes = window.attributes.apply { setCanPlayMoveAnimation(false) }
        }
    }
    val scroll = rememberScrollState()
    if (!rememberSystemAnimationsEnabled()) return fadingVerticalScroll(scroll)
    val heights = remember { TimerPageHeights() }
    val progress by animateFloatAsState(
        targetValue = if (custom) 1f else 0f,
        animationSpec = SurfaceMotion.Open.spec(),
        label = "default timer page",
    )
    return animateChoiceViewport(custom, heights) { progress }.fadingVerticalScroll(scroll)
}

/** The last placed height of each page, retained through a reversal without keeping its controls mounted. */
private class TimerPageHeights {
    var presets: Int? = null
    var editor: Int? = null
}

/**
 * The native dialog can probe more than one size in a traversal. Only a page change starts motion.
 * Take the incoming height from this measure and the outgoing height from its last placement.
 * Widen the clip for the selection highlight without changing the text width.
 */
private fun Modifier.animateChoiceViewport(
    custom: Boolean,
    heights: TimerPageHeights,
    progress: () -> Float,
): Modifier =
    layout { measurable, constraints ->
        val side = ChoiceDialogDefaults.RowOverhang.roundToPx()
        val child = measurable.measure(constraints.offset(horizontal = 2 * side))
        layout(child.width - 2 * side, child.height) { child.place(-side, 0) }
    }.clipToBounds()
        .layout { measurable, constraints ->
            val child = measurable.measure(constraints)
            val from = if (custom) heights.presets else heights.editor
            val fraction = if (custom) progress() else 1f - progress()
            val height = lerp(from ?: child.height, child.height, fraction)
            layout(child.width, constraints.constrainHeight(height)) {
                if (custom) heights.editor = child.height else heights.presets = child.height
                child.place(0, 0)
            }
        }.padding(horizontal = ChoiceDialogDefaults.RowOverhang)

/** The default's scope, shown above the rows. */
@Suppress("FunctionNaming")
@Composable
private fun DefaultDisappearingIntro(explainer: String) {
    Text(
        explainer,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Test tag on the default-timer dialog. */
internal const val DEFAULT_DISAPPEARING_DIALOG_TAG = "privacy.default_disappearing.dialog"

/** Custom starts at one minute when the default is Off, as the chat sheet's custom page does. */
private const val DEFAULT_CUSTOM_START_SECS = 60L

/** Human label for a disappearing timer in seconds. */
@Composable
internal fun disappearingMessagesLabel(secs: Long): String =
    when (val spec = disappearingLabelSpec(secs)) {
        DisappearingLabelSpec.Off -> stringResource(R.string.disappearing_off)
        is DisappearingLabelSpec.Preset -> stringResource(spec.resId)
        is DisappearingLabelSpec.Seconds -> disappearingCountLabel(R.plurals.disappearing_seconds_count, spec.count)
        is DisappearingLabelSpec.Minutes -> disappearingCountLabel(R.plurals.disappearing_minutes_count, spec.count)
        is DisappearingLabelSpec.Hours -> disappearingCountLabel(R.plurals.disappearing_hours_count, spec.count)
        is DisappearingLabelSpec.Days -> disappearingCountLabel(R.plurals.disappearing_days_count, spec.count)
        is DisappearingLabelSpec.Weeks -> disappearingCountLabel(R.plurals.disappearing_weeks_count, spec.count)
        is DisappearingLabelSpec.Months -> disappearingCountLabel(R.plurals.disappearing_months_count, spec.count)
        is DisappearingLabelSpec.Years -> disappearingCountLabel(R.plurals.disappearing_years_count, spec.count)
    }

/** Label for a protocol retention value. Past `Long.MAX_VALUE` it reads as the longest duration, never negative. */
@Composable
internal fun disappearingMessagesLabel(secs: ULong): String = disappearingMessagesLabel(secs.clampedDisappearingSecs())

/** Formats the exact [count]; the plural form comes from [disappearingPluralQuantity], which fits an `Int`. */
@Composable
private fun disappearingCountLabel(
    @PluralsRes id: Int,
    count: Long,
): String = pluralStringResource(id, disappearingPluralQuantity(count), count)
