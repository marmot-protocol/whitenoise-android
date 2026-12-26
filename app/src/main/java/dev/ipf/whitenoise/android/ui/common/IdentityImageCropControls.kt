package dev.ipf.whitenoise.android.ui.common

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.IDENTITY_IMAGE_MAX_ZOOM
import dev.ipf.whitenoise.android.media.IdentityImageCrop
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlin.math.roundToInt

/**
 * One fixed adjustment that a crop control or a TalkBack action makes, so someone who cannot pinch or drag can still
 * frame the picture.
 *
 * A move names the way the picture travels on screen, as a drag would: moving it left shows more of its right side.
 */
internal enum class IdentityImageCropStep(
    val testTag: String,
    @param:StringRes val label: Int,
) {
    ZoomOut("identity_crop.zoom_out", R.string.media_viewer_zoom_out),
    ZoomIn("identity_crop.zoom_in", R.string.media_viewer_zoom_image),
    MoveLeft("identity_crop.move_left", R.string.identity_crop_move_left),
    MoveUp("identity_crop.move_up", R.string.identity_crop_move_up),
    MoveDown("identity_crop.move_down", R.string.identity_crop_move_down),
    MoveRight("identity_crop.move_right", R.string.identity_crop_move_right),
    ;

    /** True for the two zoom steps, whose result is a zoom level rather than a position. */
    val zooms: Boolean get() = this == ZoomOut || this == ZoomIn
}

/** Each zoom step multiplies or divides the zoom by this, so about ten steps cross the whole range. */
private const val ZOOM_STEP_FACTOR = 1.25f

/** Each move shifts the picture by this share of the mask: fine enough to centre a face, ten steps to cross it. */
private const val MOVE_STEP_SHARE = 0.1f

/** A move is a drag across a mask one unit wide, so [IdentityImageCrop.pannedBy] reads it as a share of the mask. */
private const val UNIT_MASK = 1f

private const val PERCENT = 100f

/** The arrow icon points up; each move turns it toward the way the picture travels. */
private const val QUARTER_TURN_DEGREES = 90f

/**
 * The crop after one [step], through the clamps the gestures use: [IdentityImageCrop.zoomedBy] holds the zoom in range
 * and [IdentityImageCrop.pannedBy] keeps the picture covering the mask. A move is a drag of a tenth of the mask, so it
 * follows the picture's quarter turns exactly as a finger would.
 */
internal fun IdentityImageCrop.stepped(
    step: IdentityImageCropStep,
    oriented: EditorPixelSize,
): IdentityImageCrop =
    when (step) {
        IdentityImageCropStep.ZoomOut -> zoomedBy(1f / ZOOM_STEP_FACTOR)
        IdentityImageCropStep.ZoomIn -> zoomedBy(ZOOM_STEP_FACTOR)
        IdentityImageCropStep.MoveLeft -> pannedBy(-MOVE_STEP_SHARE, 0f, UNIT_MASK, oriented)
        IdentityImageCropStep.MoveUp -> pannedBy(0f, -MOVE_STEP_SHARE, UNIT_MASK, oriented)
        IdentityImageCropStep.MoveDown -> pannedBy(0f, MOVE_STEP_SHARE, UNIT_MASK, oriented)
        IdentityImageCropStep.MoveRight -> pannedBy(MOVE_STEP_SHARE, 0f, UNIT_MASK, oriented)
    }

/** Whether [step] would change what the mask shows. A control whose step would not, at a clamp, is disabled. */
internal fun IdentityImageCrop.canStep(
    step: IdentityImageCropStep,
    oriented: EditorPixelSize,
): Boolean {
    val next = stepped(step, oriented)
    return if (step.zooms) next.zoom != zoom else next.rectFor(oriented) != rectFor(oriented)
}

/** The zoom the crop shows, as TalkBack reads it on the crop area and after a zoom step. */
internal fun identityImageCropZoomLabel(
    crop: IdentityImageCrop,
    resources: Resources,
): String {
    val percent = (crop.zoom.coerceIn(1f, IDENTITY_IMAGE_MAX_ZOOM) * PERCENT).roundToInt()
    return resources.getString(R.string.media_viewer_image_scale, percent)
}

/** What TalkBack says after [step] leaves the crop at [result]: the new zoom, or which way the picture moved. */
internal fun identityImageCropStepAnnouncement(
    step: IdentityImageCropStep,
    result: IdentityImageCrop,
    resources: Resources,
): String =
    when (step) {
        IdentityImageCropStep.ZoomOut, IdentityImageCropStep.ZoomIn -> identityImageCropZoomLabel(result, resources)
        IdentityImageCropStep.MoveLeft -> resources.getString(R.string.identity_crop_moved_left)
        IdentityImageCropStep.MoveUp -> resources.getString(R.string.identity_crop_moved_up)
        IdentityImageCropStep.MoveDown -> resources.getString(R.string.identity_crop_moved_down)
        IdentityImageCropStep.MoveRight -> resources.getString(R.string.identity_crop_moved_right)
    }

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
 * A window taller than wide stacks the controls under the crop. A wider one, such as a phone on its side, puts them
 * beside it, where they cost the crop nothing because its height already bounds it.
 */
@Composable
internal fun IdentityImageCropBody(
    modifier: Modifier,
    crop: @Composable () -> Unit,
    controls: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(modifier) {
        if (maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { crop() }
                controls(Modifier.padding(horizontal = Dimens.spaceLg))
            }
        } else {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { crop() }
                controls(Modifier.padding(vertical = Dimens.spaceMd))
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
    if (this == IdentityImageCropStep.ZoomIn) R.drawable.ic_zoom_in else R.drawable.ic_zoom_out

/** How far the upward arrow turns to point the way a move takes the picture, and not at all for a zoom. */
private fun IdentityImageCropStep.arrowDegrees(): Float =
    when (this) {
        IdentityImageCropStep.MoveLeft -> -QUARTER_TURN_DEGREES
        IdentityImageCropStep.MoveDown -> 2 * QUARTER_TURN_DEGREES
        IdentityImageCropStep.MoveRight -> QUARTER_TURN_DEGREES
        IdentityImageCropStep.ZoomOut, IdentityImageCropStep.ZoomIn, IdentityImageCropStep.MoveUp -> 0f
    }
