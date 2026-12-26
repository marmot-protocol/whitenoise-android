package dev.ipf.whitenoise.android.ui.common

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.IdentityImageCrop
import dev.ipf.whitenoise.android.media.IdentityImageCropShape
import dev.ipf.whitenoise.android.media.IdentityImageCropSource
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
import dev.ipf.whitenoise.android.media.loadIdentityImageCropSource
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import kotlin.math.roundToInt

/** Carries a crop through activity recreation, which otherwise resets the framing mid-choice. */
private val IdentityImageCropSaver =
    listSaver<IdentityImageCrop, Any>(
        save = { listOf(it.focusX, it.focusY, it.zoom, it.quarterTurnsClockwise) },
        restore = {
            IdentityImageCrop(
                focusX = it[0] as Float,
                focusY = it[1] as Float,
                zoom = it[2] as Float,
                quarterTurnsClockwise = it[3] as Int,
            )
        },
    )

/** Sizes and angles the crop surface uses, kept off the call sites detekt reads as magic numbers. */
private object IdentityImageCropDefaults {
    const val QUARTER_TURN_DEGREES = 90f
    val EdgePadding = 20.dp
    val MaskCorner = 28.dp
}

/**
 * Chooses which square of [preview] becomes an identity image.
 *
 * The mask never moves: the picture is panned and pinched beneath it, which is what keeps the
 * result square without asking anyone to match corners. Only the selected region is drawn, so this
 * preview is the published image rather than an approximation of it.
 */
@Composable
internal fun IdentityImageCropDialog(
    preview: ImageBitmap,
    sourceSize: EditorPixelSize,
    shape: IdentityImageCropShape,
    onDismiss: () -> Unit,
    onConfirm: (IdentityImageCrop) -> Unit,
    ownerKey: Any? = preview,
) {
    // Keyed on the source's dimensions rather than the preview bitmap: recreating the activity
    // decodes a new bitmap, so keying on that would discard the crop exactly when it is restored.
    var crop by
        rememberSaveable(sourceSize, stateSaver = IdentityImageCropSaver) {
            mutableStateOf(IdentityImageCrop.Centered)
        }
    val surface =
        dev.ipf.whitenoise.android.ui.design
            .rememberPopupSurfaceMotion(true, onDismiss, ownerKey = ownerKey)
    if (!surface.visible) return
    Dialog(onDismissRequest = surface.dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxSize().then(fullScreenSurfaceMotion(surface)),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .testTag("identity_crop.dialog")
                        .exposePerformanceTestTags(),
            ) {
                IdentityImageCropTopBar(onDismiss = surface.dismiss, onConfirm = {
                    val selected = crop
                    surface.close { onConfirm(selected) }
                })
                IdentityImageCropEditor(
                    preview = preview,
                    sourceSize = sourceSize,
                    shape = shape,
                    crop = crop,
                    onCrop = { transform -> crop = transform(crop) },
                    onStep = { step -> crop.stepped(step, sourceSize).takeIf { it != crop }?.also { crop = it } },
                    onRotate = { crop = crop.rotatedClockwise() },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * Close, title and accept, laid out the way the conversation photo editor already does it.
 *
 * Accepting is a text action rather than a filled task button: this is an editor being dismissed
 * with a result, not a form being submitted, and the app bar is where its flows put that.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IdentityImageCropTopBar(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    TopAppBar(
        title = { Text(stringResource(R.string.photo_editor_crop)) },
        navigationIcon = {
            IconButton(onClick = onDismiss, modifier = Modifier.testTag("identity_crop.cancel")) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.close))
            }
        },
        actions = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("identity_crop.confirm")) {
                Text(stringResource(R.string.done))
            }
        },
    )
}

/**
 * The crop and the controls that adjust it without a gesture, arranged by [IdentityImageCropBody].
 *
 * [onStep] applies a step and returns the new crop, or null when the step changed nothing. Each change is announced
 * from the dialog's own window, which is where TalkBack's focus is.
 */
@Composable
private fun IdentityImageCropEditor(
    preview: ImageBitmap,
    sourceSize: EditorPixelSize,
    shape: IdentityImageCropShape,
    crop: IdentityImageCrop,
    onCrop: ((IdentityImageCrop) -> IdentityImageCrop) -> Unit,
    onStep: (IdentityImageCropStep) -> IdentityImageCrop?,
    onRotate: () -> Unit,
    modifier: Modifier,
) {
    val announceStep = rememberIdentityImageCropStepAnnouncer()
    IdentityImageCropBody(
        modifier = modifier,
        crop = {
            IdentityImageCropCanvas(
                preview = preview,
                sourceSize = sourceSize,
                crop = crop,
                shape = shape,
                onCrop = onCrop,
                actions =
                    identityImageCropActions(crop, sourceSize) { step ->
                        onStep(step)?.let { announceStep(step, it, true) }
                    },
            )
        },
        controls = { placement ->
            IdentityImageCropControls(
                crop = crop,
                sourceSize = sourceSize,
                onStep = { step -> onStep(step)?.let { announceStep(step, it, false) } },
                onRotate = onRotate,
                modifier = placement,
            )
        },
    )
}

/**
 * The masked square that shows exactly the pixels the crop selects, as large as its slot allows.
 *
 * TalkBack reads it as the crop area with its zoom, and offers [actions] to zoom and move it without a gesture.
 */
@Composable
private fun IdentityImageCropCanvas(
    preview: ImageBitmap,
    sourceSize: EditorPixelSize,
    crop: IdentityImageCrop,
    shape: IdentityImageCropShape,
    onCrop: ((IdentityImageCrop) -> IdentityImageCrop) -> Unit,
    actions: List<CustomAccessibilityAction>,
) {
    // A gesture sends many deltas before anything recomposes, so it reports how to change the crop
    // rather than what to set it to. Handing over a value would apply every delta of a drag to
    // whichever crop happened to be captured, leaving the picture almost still under the finger.
    val currentOnCrop by rememberUpdatedState(onCrop)
    val maskShape =
        when (shape) {
            IdentityImageCropShape.Circle -> RoundedCornerShape(percent = 50)
            IdentityImageCropShape.RoundedSquare -> RoundedCornerShape(IdentityImageCropDefaults.MaskCorner)
        }
    val areaLabel = stringResource(R.string.identity_crop_area)
    val zoomLabel = identityImageCropZoomLabel(crop, LocalResources.current)
    Box(
        modifier =
            Modifier
                .padding(IdentityImageCropDefaults.EdgePadding)
                .aspectRatio(1f)
                .clip(maskShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .semantics {
                    contentDescription = areaLabel
                    stateDescription = zoomLabel
                    customActions = actions
                }.testTag("identity_crop.canvas"),
    ) {
        Canvas(
            modifier =
                Modifier.fillMaxSize().pointerInput(sourceSize) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val viewport = size.width.toFloat()
                        currentOnCrop { previous ->
                            previous.zoomedBy(zoom).pannedBy(pan.x, pan.y, viewport, sourceSize)
                        }
                    }
                },
        ) {
            val rect = crop.rectFor(sourceSize)
            val srcOffset =
                IntOffset(
                    (rect.left * preview.width).roundToInt(),
                    (rect.top * preview.height).roundToInt(),
                )
            val srcSize =
                IntSize(
                    (rect.width * preview.width).roundToInt().coerceAtLeast(1),
                    (rect.height * preview.height).roundToInt().coerceAtLeast(1),
                )
            rotate(IdentityImageCropDefaults.QUARTER_TURN_DEGREES * crop.quarterTurnsClockwise) {
                drawImage(
                    image = preview,
                    srcOffset = srcOffset,
                    srcSize = srcSize,
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                    filterQuality = FilterQuality.Medium,
                )
            }
        }
    }
}

/**
 * Fullscreen windows without a valid launch control fade; they never invent a popup-sized origin.
 * A fading window takes touches once its rows are visible (`presence > 0`). A window that grows out of its source
 * hides rows outside the growing shape, so it waits until it settles. Closing exits stay guarded.
 */
@Composable
internal fun fullScreenSurfaceMotion(
    surface: PopupSurfaceMotion,
    fade: () -> Boolean = { true },
): Modifier {
    DialogWindowMotion(surface.presence, dimAmount = 0f)
    val fades = rememberUpdatedState(fade)
    // Composition changes only when a morph settles; the fade's invisible first frame is left to the pointer guard.
    val revealed by remember(surface.presence) {
        derivedStateOf { fades.value() || surface.presence.value >= 1f }
    }
    val acceptsInput = surface.acceptsInput && revealed
    return Modifier
        .graphicsLayer { alpha = if (fade()) surface.presence.value else 1f }
        .then(if (acceptsInput) Modifier else Modifier.clearAndSetSemantics {})
        .onPreviewKeyEvent { !acceptsInput && it.key != Key.Back }
        .pointerInput(surface) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (!surface.acceptsInput || !fullScreenRowsVisible(surface.presence.value, fades.value())) {
                        event.changes.forEach { it.consume() }
                    }
                }
            }
        }
}

/** A fading window shows every row once [presence] > 0; a window growing from its source shows them all at 1. */
internal fun fullScreenRowsVisible(
    presence: Float,
    fades: Boolean,
): Boolean = if (fades) presence > 0f else presence >= 1f

/**
 * Puts a crop between picking a picture and publishing it as an identity image.
 *
 * [onCropped] receives the original bytes alongside the chosen crop rather than a finished draft,
 * so each screen keeps the loading, failure and cancellation handling it already had around its own
 * upload. A picture that cannot be read dismisses straight away and leaves that handling to run.
 */
@Composable
internal fun IdentityImageCropFlow(
    uri: Uri?,
    shape: IdentityImageCropShape,
    onDismiss: () -> Unit,
    onUnreadable: (Uri) -> Unit,
    onCropped: (ByteArray, IdentityImageCrop) -> Unit,
) {
    val context = LocalContext.current
    var source by remember(uri) { mutableStateOf<IdentityImageCropSource?>(null) }
    LaunchedEffect(uri) {
        if (uri == null) return@LaunchedEffect
        val loaded =
            loadIdentityImageCropSource(
                context.contentResolver,
                uri,
                // RoundedSquare is the group-image surface; profile avatars retain their existing decoder.
                prepareGroupImage = shape == IdentityImageCropShape.RoundedSquare,
            )
        if (loaded == null) {
            onDismiss()
            onUnreadable(uri)
        } else {
            source = loaded
        }
    }
    val ready = source
    if (uri != null && ready != null) {
        IdentityImageCropDialog(
            preview = ready.preview.asImageBitmap(),
            sourceSize = ready.orientedSize,
            shape = shape,
            ownerKey = uri to ready,
            onDismiss = onDismiss,
            onConfirm = { crop -> onCropped(ready.bytes, crop) },
        )
    }
}
