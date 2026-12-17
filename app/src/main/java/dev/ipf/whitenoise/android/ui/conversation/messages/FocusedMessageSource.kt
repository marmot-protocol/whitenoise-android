@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.ceil

private const val FOCUSED_MEDIA_SNAPSHOT_TIMEOUT_MILLIS = 1_000L

/** Full screen-space bounds plus the portion the transcript actually drew. */
internal data class FocusedMessageSourceBounds(
    val full: Rect,
    val visible: Rect,
)

/** The transcript can draw again once the popup has drawn over its current, possibly moved row. */
@Stable
internal class FocusedMessageLanding(
    initialBounds: FocusedMessageSourceBounds,
) {
    var bounds by mutableStateOf(initialBounds)
        private set
    var drawnBounds by mutableStateOf<FocusedMessageSourceBounds?>(null)
        private set
    private var presentedBounds by mutableStateOf<FocusedMessageSourceBounds?>(null)

    /** Publish any reflow and keep the row hidden until the popup matches its geometry. */
    fun canReveal(current: FocusedMessageSourceBounds?): Boolean {
        if (current == null) return false
        bounds = current
        return current == presentedBounds && current == drawnBounds
    }

    /** Accept the exact bounds the popup just drew, which may be older than the row. */
    fun acknowledge(painted: FocusedMessageSourceBounds) {
        drawnBounds = painted
    }

    /** Release a matching row after the frame with these popup bounds had time to present. */
    fun present(drawn: FocusedMessageSourceBounds) {
        presentedBounds = drawn
    }
}

/** The row's drawing belongs to this menu opening and is released with the row. */
@Stable
internal class FocusedMessageSource(
    private val hasMedia: Boolean,
    private val press: MessageBubblePressState,
    private val mine: Boolean,
) {
    var recording by mutableStateOf<GraphicsLayer?>(null)
        private set
    var mediaPicture by mutableStateOf<ImageBitmap?>(null)
        private set
    var mediaCaptureComplete by mutableStateOf(false)
        private set
    private var ownedByOverlay by mutableStateOf(false)
    var drawnInTranscript by mutableStateOf(false)
        private set
    var landing by mutableStateOf<FocusedMessageLanding?>(null)
        private set

    /** A cached row layer must remain visible during preparation and redraw for an aligned return. */
    val lifted: Boolean get() = ownedByOverlay && landing == null

    /** Retire the prior host draw when the popup takes over. */
    fun routeDrawingToOverlay(overlayOwnsDrawing: Boolean) {
        if (overlayOwnsDrawing && !ownedByOverlay) drawnInTranscript = false
        if (!overlayOwnsDrawing) landing = null
        ownedByOverlay = overlayOwnsDrawing
    }

    /** Keep the transcript hidden until its live bounds match the returned popup picture. */
    fun prepareLanding(bounds: FocusedMessageSourceBounds): FocusedMessageLanding {
        routeDrawingToOverlay(true)
        drawnInTranscript = false
        val returning = FocusedMessageLanding(bounds)
        landing = returning
        return returning
    }

    private val ready: Boolean get() = recording != null && (!hasMedia || mediaCaptureComplete)
    val isMedia: Boolean get() = hasMedia
    val canTravel: Boolean get() = ready && (!hasMedia || mediaPicture != null)
    val drawingWidth: Int get() = mediaPicture?.width ?: recording?.size?.width ?: 0
    val naturalWidthPx: Int
        get() = drawingWidth.takeIf { it > 0 } ?: bounds()?.full?.width?.let { ceil(it).toInt() } ?: 0

    /** Capture pixels while descendant graphics layers still use the natural transcript measurement. */
    suspend fun captureMediaPicture() {
        val natural = recording ?: return
        mediaPicture =
            withTimeoutOrNull(FOCUSED_MEDIA_SNAPSHOT_TIMEOUT_MILLIS) {
                runCatchingCancellable { natural.toImageBitmap() }.getOrNull()
            }
        mediaCaptureComplete = true
    }

    /** Draw the same natural-sized picture in the host row and at the start of the flight. */
    fun drawPicture(scope: DrawScope) =
        with(scope) {
            val bitmap = mediaPicture
            if (bitmap != null) drawImage(bitmap) else recording?.let { drawLayer(it) }
        }

    /** Fits natural media uniformly inside [bounds] and keeps text bubbles at crisp 1:1 scale. */
    fun drawTravelPicture(
        scope: DrawScope,
        bounds: Rect,
    ) = with(scope) {
        val width = drawingWidth.takeIf { it > 0 } ?: return@with
        val bitmap = mediaPicture
        val factor =
            when {
                bitmap != null -> minOf(bounds.width / width, bounds.height / bitmap.height)
                width > bounds.width + 1f -> bounds.width / width
                else -> 1f
            }
        val alignRight = mine == (layoutDirection == LayoutDirection.Ltr)
        val inset = if (alignRight) bounds.width - width * factor else 0f
        withTransform({
            translate(bounds.left + inset, bounds.top)
            if (factor != 1f) scale(factor, factor, Offset.Zero)
        }) { drawPicture(this) }
    }

    /** Use current, clipped coordinates so a detached or scrolled-out row cannot be a landing target. */
    fun bounds(): FocusedMessageSourceBounds? {
        val layout = press.messageCoordinates[0]?.takeIf { it.isAttached } ?: return null
        val full = layout.boundsInWindow(clipBounds = false)
        val visible = layout.boundsInWindow()
        val screen = layout.positionOnScreen()
        val hasVisibleArea = !visible.isEmpty && !full.isEmpty
        return if (hasVisibleArea && screen.x.isFinite() && screen.y.isFinite()) {
            val screenOffset = screen - full.topLeft
            FocusedMessageSourceBounds(full.translate(screenOffset), visible.translate(screenOffset))
        } else {
            null
        }
    }

    /** Keep the row's input and layout alive while routing its drawing to the popup. */
    fun draw(
        scope: ContentDrawScope,
        original: GraphicsLayer,
        mediaPass: GraphicsLayer?,
    ) = with(scope) {
        if (mediaPicture == null && size.width > 0f && size.height > 0f) {
            original.record { this@with.drawContent() }
            recording = original
        } else if (mediaPass != null) {
            // Draw the compact children so their live media layer updates beneath the retained source picture.
            mediaPass.record { this@with.drawContent() }
        }
        val showInTranscript = !ownedByOverlay || landing?.canReveal(bounds()) == true
        if (showInTranscript) {
            if (recording != null) drawPicture(this) else drawContent()
        }
        drawnInTranscript = showInTranscript
    }
}

/** Source capture and existing compact media capture, active only for the focused row. */
internal class FocusedMessageCapture(
    val source: FocusedMessageSource?,
    val anchorModifier: Modifier,
    val mediaModifier: Modifier,
    val mediaLayer: GraphicsLayer?,
    val mediaReady: Boolean,
) {
    val measureFocusedMedia: Boolean get() = source?.mediaPicture != null
}

/** Records the selected bubble before asking its media children for the focused measurement. */
@Composable
internal fun rememberFocusedMessageCapture(
    press: MessageBubblePressState,
    active: Boolean,
    hasMedia: Boolean,
    mine: Boolean,
): FocusedMessageCapture {
    val source =
        remember(press, active, hasMedia, mine) {
            if (active) FocusedMessageSource(hasMedia, press, mine) else null
        }
    val anchor = Modifier.onPlaced { press.messageCoordinates[0] = it }
    if (source == null) return FocusedMessageCapture(null, anchor, Modifier, null, false)
    val original = rememberGraphicsLayer()
    val recording = source.recording
    if (hasMedia && recording != null) CaptureNaturalMedia(source, recording)
    val compactMedia = source.mediaPicture != null
    val mediaPass = if (compactMedia) rememberGraphicsLayer() else null
    val mediaLayer = if (hasMedia) rememberGraphicsLayer() else null
    // Capture the natural layer on the first draw so a failed bitmap capture can still open the menu.
    // A successful capture needs a new draw at the compact measurement before the menu can open.
    var mediaReady by remember(mediaLayer, compactMedia) { mutableStateOf(false) }
    val windowWidth =
        LocalWindowInfo.current.containerSize.width
            .takeIf { it > 0 } ?: Int.MAX_VALUE
    val widthLimit =
        with(LocalDensity.current) {
            val columnWidth = minOf(windowWidth, FocusedStackMaximumWidth.roundToPx())
            (columnWidth - (FocusedStackHorizontalPadding * 2).roundToPx()).coerceAtLeast(1)
        }
    val mediaModifier =
        Modifier
            .focusedMediaFootprint(focused = compactMedia, maximumPreviewWidth = widthLimit, mine = mine)
            .onSizeChanged { press.focusedMediaSize = it }
            .drawWithContent {
                if (mediaLayer == null) {
                    drawContent()
                } else {
                    mediaLayer.record { this@drawWithContent.drawContent() }
                    mediaReady = true
                    drawLayer(mediaLayer)
                }
            }
    return FocusedMessageCapture(
        source = source,
        anchorModifier = anchor.drawWithContent { source.draw(this, original, mediaPass) },
        mediaModifier = mediaModifier,
        mediaLayer = mediaLayer,
        mediaReady = source.mediaCaptureComplete && mediaReady,
    )
}

/** A source's first natural recording is the only bitmap capture for that menu opening. */
@Composable
private fun CaptureNaturalMedia(
    source: FocusedMessageSource,
    recording: GraphicsLayer,
) {
    LaunchedEffect(source, recording) { source.captureMediaPicture() }
}
