package dev.ipf.whitenoise.android.ui.common

import android.content.res.Resources
import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.IDENTITY_IMAGE_MAX_ZOOM
import dev.ipf.whitenoise.android.media.IdentityImageCrop
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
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
        IdentityImageCropStep.ZoomOut -> zoomedBy(1f / ZOOM_STEP_FACTOR, oriented)
        IdentityImageCropStep.ZoomIn -> zoomedBy(ZOOM_STEP_FACTOR, oriented)
        IdentityImageCropStep.MoveLeft -> pannedBy(-MOVE_STEP_SHARE, 0f, UNIT_MASK, oriented)
        IdentityImageCropStep.MoveUp -> pannedBy(0f, -MOVE_STEP_SHARE, UNIT_MASK, oriented)
        IdentityImageCropStep.MoveDown -> pannedBy(0f, MOVE_STEP_SHARE, UNIT_MASK, oriented)
        IdentityImageCropStep.MoveRight -> pannedBy(MOVE_STEP_SHARE, 0f, UNIT_MASK, oriented)
    }

/**
 * The crop after one [step], or null when the step would not change what the mask shows — at a clamp, or when a move
 * would only pull back a focus that zooming out left past the edge. The buttons, the TalkBack actions and the dialog
 * all ask this, so a step that is offered always moves the picture and a step that is announced always did.
 */
internal fun IdentityImageCrop.steppedOrNull(
    step: IdentityImageCropStep,
    oriented: EditorPixelSize,
): IdentityImageCrop? {
    val next = stepped(step, oriented)
    val changed = if (step.zooms) next.zoom != zoom else next.rectFor(oriented) != rectFor(oriented)
    return next.takeIf { changed }
}

/** Whether [step] would change what the mask shows. A control whose step would not, at a clamp, is disabled. */
internal fun IdentityImageCrop.canStep(
    step: IdentityImageCropStep,
    oriented: EditorPixelSize,
): Boolean = steppedOrNull(step, oriented) != null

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
