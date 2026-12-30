package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.IdentityImageCrop
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** The arrow icon points up; each move turns it toward the way the picture travels. */
private const val QUARTER_TURN_DEGREES = 90f

/**
 * Speaks a step's result: the new zoom, or which way the picture moved.
 *
 * A polite live region stays silent when its text does not change, so moving left twice would be heard once. Each
 * step is announced instead, as the voice recorder announces that it stopped. A zoom chosen from the crop area's own
 * TalkBack actions is left to the area's state description, which TalkBack reads when the focused node's state
 * changes, so it is not heard twice.
 */
@Composable
internal fun rememberIdentityImageCropStepAnnouncer(): (IdentityImageCropStep, IdentityImageCrop, Boolean) -> Unit {
    val view = LocalView.current
    val resources = LocalResources.current
    return remember(view, resources) {
        { step, result, fromCropArea ->
            if (!(fromCropArea && step.zooms)) {
                @Suppress("DEPRECATION")
                view.announceForAccessibility(identityImageCropStepAnnouncement(step, result, resources))
            }
        }
    }
}

/**
 * The same steps as the controls, offered as TalkBack actions on the crop area so they work without finding the
 * buttons. Only the steps that would change the crop are offered, as the disabled buttons are skipped.
 */
@Composable
internal fun identityImageCropActions(
    crop: IdentityImageCrop,
    oriented: EditorPixelSize,
    onStep: (IdentityImageCropStep) -> Unit,
): List<CustomAccessibilityAction> {
    val labels = IdentityImageCropStep.entries.associateWith { stringResource(it.label) }
    return IdentityImageCropStep.entries.filter { crop.canStep(it, oriented) }.map { step ->
        CustomAccessibilityAction(labels.getValue(step)) {
            onStep(step)
            true
        }
    }
}

/**
 * Lays the crop and its controls out so the crop keeps as much room as the window allows.
 *
 * The controls go under the crop or beside it, whichever leaves the crop the larger square: under it on a phone held
 * upright, beside it on a phone on its side, where its height already bounds the crop, and under it again in a short
 * split-screen window that is wider than tall but too narrow to spare the controls' width.
 */
@Composable
internal fun IdentityImageCropBody(
    modifier: Modifier,
    crop: @Composable () -> Unit,
    controls: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box(contentAlignment = Alignment.Center) { crop() }
            controls()
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val panel = measurables[1].measure(constraints.copy(minWidth = 0, minHeight = 0))
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val sideGap = Dimens.spaceLg.roundToPx()
        val belowGap = Dimens.spaceMd.roundToPx()
        val besideWidth = (width - panel.width - 2 * sideGap).coerceAtLeast(0)
        val belowHeight = (height - panel.height - 2 * belowGap).coerceAtLeast(0)
        val beside = minOf(besideWidth, height) > minOf(width, belowHeight)
        val area =
            measurables[0].measure(
                if (beside) Constraints.fixed(besideWidth, height) else Constraints.fixed(width, belowHeight),
            )
        layout(width, height) {
            area.placeRelative(0, 0)
            if (beside) {
                panel.placeRelative(besideWidth + sideGap, (height - panel.height) / 2)
            } else {
                panel.placeRelative((width - panel.width) / 2, belowHeight + belowGap)
            }
        }
    }
}

/**
 * Zoom, turn and move controls, so the picture can be framed with single taps alone.
 *
 * Zoom and turn share the first row and the moves fill the second. The moves keep left on the left in a right-to-left
 * layout: they push the picture across the screen, which is never mirrored. Every button keeps the 48 dp touch target
 * and is disabled when its step would not change the crop.
 */
@Composable
internal fun IdentityImageCropControls(
    crop: IdentityImageCrop,
    sourceSize: EditorPixelSize,
    onStep: (IdentityImageCropStep) -> Unit,
    onRotate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
            IdentityImageCropStepButton(IdentityImageCropStep.ZoomOut, crop, sourceSize, onStep)
            IdentityImageCropStepButton(IdentityImageCropStep.ZoomIn, crop, sourceSize, onStep)
            FilledTonalIconButton(onClick = onRotate, modifier = Modifier.testTag("identity_crop.rotate")) {
                Icon(
                    painterResource(R.drawable.ic_refresh),
                    contentDescription = stringResource(R.string.photo_editor_rotate_clockwise),
                )
            }
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                IdentityImageCropMoves.forEach { step -> IdentityImageCropStepButton(step, crop, sourceSize, onStep) }
            }
        }
    }
}

/** The moves in on-screen order, left to right. */
private val IdentityImageCropMoves =
    listOf(
        IdentityImageCropStep.MoveLeft,
        IdentityImageCropStep.MoveUp,
        IdentityImageCropStep.MoveDown,
        IdentityImageCropStep.MoveRight,
    )

/** One step's tonal icon button, named for TalkBack and disabled while its step would leave [crop] unchanged. */
@Composable
private fun IdentityImageCropStepButton(
    step: IdentityImageCropStep,
    crop: IdentityImageCrop,
    sourceSize: EditorPixelSize,
    onStep: (IdentityImageCropStep) -> Unit,
) {
    FilledTonalIconButton(
        onClick = { onStep(step) },
        enabled = crop.canStep(step, sourceSize),
        modifier = Modifier.testTag(step.testTag),
    ) {
        Icon(
            painterResource(if (step.zooms) step.zoomIcon() else R.drawable.ic_arrow_upward),
            contentDescription = stringResource(step.label),
            modifier = Modifier.rotate(step.arrowDegrees()),
        )
    }
}

/** The magnifier for a zoom step. */
private fun IdentityImageCropStep.zoomIcon(): Int =
    when (this) {
        IdentityImageCropStep.ZoomIn -> R.drawable.ic_zoom_in
        else -> R.drawable.ic_zoom_out
    }

/** How far the upward arrow turns to point the way a move takes the picture, and not at all for a zoom. */
private fun IdentityImageCropStep.arrowDegrees(): Float =
    when (this) {
        IdentityImageCropStep.MoveLeft -> -QUARTER_TURN_DEGREES
        IdentityImageCropStep.MoveDown -> 2 * QUARTER_TURN_DEGREES
        IdentityImageCropStep.MoveRight -> QUARTER_TURN_DEGREES
        IdentityImageCropStep.ZoomOut, IdentityImageCropStep.ZoomIn, IdentityImageCropStep.MoveUp -> 0f
    }
