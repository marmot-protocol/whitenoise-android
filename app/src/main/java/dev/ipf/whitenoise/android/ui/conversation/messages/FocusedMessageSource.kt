package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo

/** Full screen-space bounds plus the portion the transcript actually drew. */
internal data class FocusedMessageSourceBounds(
    val full: Rect,
    val visible: Rect,
)

/** The row's drawing belongs to this menu opening and is released with the row. */
@Stable
internal class FocusedMessageSource {
    var recording by mutableStateOf<GraphicsLayer?>(null)
        private set
    var ownedByOverlay by mutableStateOf(false)
    var coordinates: LayoutCoordinates? = null

    /** Use current, clipped coordinates so a detached or scrolled-out row cannot be a landing target. */
    fun bounds(): FocusedMessageSourceBounds? {
        val layout = coordinates?.takeIf { it.isAttached } ?: return null
        val full = layout.boundsInWindow(clipBounds = false)
        val visible = layout.boundsInWindow()
        val screen = layout.positionOnScreen()
        return if (screen.x.isFinite() && screen.y.isFinite() && !visible.isEmpty && !full.isEmpty) {
            val screenOffset = screen - full.topLeft
            FocusedMessageSourceBounds(full.translate(screenOffset), visible.translate(screenOffset))
        } else {
            null
        }
    }

    /** Keep the first, natural-size drawing available while the media tree measures its compact preview. */
    fun draw(
        scope: ContentDrawScope,
        original: GraphicsLayer,
        mediaPass: GraphicsLayer?,
    ) = with(scope) {
        if (recording == null && size.width > 0f && size.height > 0f) {
            original.record { this@with.drawContent() }
            recording = original
        } else if (mediaPass != null) {
            mediaPass.record { this@with.drawContent() }
        }
        if (!ownedByOverlay) {
            val layer = recording
            if (layer != null) drawLayer(layer) else drawContent()
        }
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
    val measureFocusedMedia: Boolean get() = source?.recording != null
}

/** Records the selected bubble before asking its media children for the focused measurement. */
@Composable
internal fun rememberFocusedMessageCapture(
    press: MessageBubblePressState,
    active: Boolean,
    hasMedia: Boolean,
    mine: Boolean,
): FocusedMessageCapture {
    val source = remember(press, active) { if (active) FocusedMessageSource() else null }
    val anchor = Modifier.onPlaced {
        press.messageCoordinates[0] = it
        source?.coordinates = it
    }
    if (source == null) return FocusedMessageCapture(null, anchor, Modifier, null, false)
    val original = rememberGraphicsLayer()
    val hasRecording = source.recording != null
    val mediaPass = if (hasMedia && hasRecording) rememberGraphicsLayer() else null
    val mediaLayer = if (mediaPass != null) rememberGraphicsLayer() else null
    var mediaReady by remember(mediaLayer) { mutableStateOf(false) }
    val windowWidth = LocalWindowInfo.current.containerSize.width.takeIf { it > 0 } ?: Int.MAX_VALUE
    val widthLimit =
        with(LocalDensity.current) {
            val columnWidth = minOf(windowWidth, FocusedStackMaximumWidth.roundToPx())
            (columnWidth - (FocusedStackHorizontalPadding * 2).roundToPx()).coerceAtLeast(1)
        }
    val mediaModifier =
        Modifier
            .focusedMediaFootprint(focused = hasRecording, maximumPreviewWidth = widthLimit, mine = mine)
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
        mediaReady = mediaReady,
    )
}
