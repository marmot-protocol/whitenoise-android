package dev.ipf.whitenoise.android.ui.common

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LayerOutsets
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.floor

// Foundation scroll containers permit 30dp of sideways shadow overflow. Keep it while masking.
private val SCROLL_SHADOW_OUTSET = 30.dp
private val SCROLL_LAYER_OUTSETS = LayerOutsets(left = SCROLL_SHADOW_OUTSET, right = SCROLL_SHADOW_OUTSET)

/** The resolved bands of one vertical edge mask, in px of the masked content's height. */
private class VerticalEdgeFadeBands(
    val clear: Float,
    val top: Float,
    val bottom: Float,
) {
    // Matches stops(): with no band the mask leaves everything opaque, even an inset that covers the whole height.
    val paintsNothing get() = top <= 0f && bottom <= 0f
}

/**
 * The single arithmetic behind both the painted mask and its fully opaque interval.
 *
 * [bottomInsetPx] reserves a strip painted underneath foreground chrome. Fades that would overlap
 * share the remaining clear height rather than inverting their stops.
 */
private fun verticalEdgeFadeBands(
    heightPx: Float,
    topFadePx: Float,
    bottomFadePx: Float,
    bottomInsetPx: Float,
    maxBandFraction: Float,
): VerticalEdgeFadeBands {
    val inset = bottomInsetPx.coerceIn(0f, heightPx)
    val clear = heightPx - inset
    // Preserve proportional legacy composer geometry; ordinary viewports opt into the tighter cap.
    val bandLimit = if (maxBandFraction >= 1f) Float.POSITIVE_INFINITY else clear * maxBandFraction.coerceIn(0f, 1f)
    val requestedTop = topFadePx.coerceIn(0f, bandLimit)
    val requestedBottom =
        bottomFadePx.coerceIn(0f, bandLimit).let { if (inset > 0f) it.coerceAtLeast(1f) else it }
    val requested = requestedTop + requestedBottom
    val scale = if (requested > clear && requested > 0f) clear / requested else 1f
    return VerticalEdgeFadeBands(clear = clear, top = requestedTop * scale, bottom = requestedBottom * scale)
}

/**
 * The interval, in px from the content's top, that the same mask leaves at full opacity.
 *
 * Callers that must keep something fully legible — speech follow placing a sentence — exclude the
 * fade through its opaque edge with this, rather than adding an offset of their own. Returns null
 * when nothing is left at full opacity.
 */
internal fun verticalEdgeFadeOpaqueRange(
    heightPx: Float,
    topFadePx: Float,
    bottomFadePx: Float,
    bottomInsetPx: Float = 0f,
    maxBandFraction: Float = 1f,
): ClosedFloatingPointRange<Float>? {
    if (heightPx <= 0f) return null
    val bands = verticalEdgeFadeBands(heightPx, topFadePx, bottomFadePx, bottomInsetPx, maxBandFraction)
    val top = bands.top
    val bottom = bands.clear - bands.bottom
    return if (bottom > top) top..bottom else null
}

/** The mask as gradient stops over [heightPx], or null when it leaves everything opaque. */
private fun VerticalEdgeFadeBands.stops(heightPx: Float): List<Pair<Float, Color>>? {
    if (top <= 0f && bottom <= 0f) return null
    val inset = heightPx - clear
    val topStop = (top / heightPx).coerceIn(0f, 1f)
    val bottomStop = ((clear - bottom) / heightPx).coerceIn(topStop, 1f)
    val clearStop = (clear / heightPx).coerceIn(bottomStop, 1f)
    return buildList {
        if (top > 0f) {
            add(0f to Color.Transparent)
            add(topStop to Color.Black)
        } else {
            add(0f to Color.Black)
        }
        if (bottom > 0f) {
            add(bottomStop to Color.Black)
            add(clearStop to Color.Transparent)
        }
        if (inset > 0f) {
            add(1f to Color.Transparent)
        } else if (bottom <= 0f) {
            add(1f to Color.Black)
        }
    }
}

/**
 * Produces monotonic alpha-mask stops for content that dissolves at its vertical edges.
 *
 * [bottomInsetPx] reserves a strip painted underneath foreground chrome. Fades that would overlap
 * share the remaining clear height rather than inverting their stops.
 */
internal fun verticalEdgeFadeStops(
    heightPx: Float,
    topFadePx: Float,
    bottomFadePx: Float,
    bottomInsetPx: Float = 0f,
    maxBandFraction: Float = 1f,
): List<Pair<Float, Color>>? {
    if (heightPx <= 0f) return null
    return verticalEdgeFadeBands(heightPx, topFadePx, bottomFadePx, bottomInsetPx, maxBandFraction).stops(heightPx)
}

/** Applies a theme-independent destination-in mask to the receiver's scrolling content. */
internal fun Modifier.verticalEdgeFade(
    topFade: Dp,
    bottomFade: Dp,
    bottomInset: Dp = 0.dp,
): Modifier = verticalEdgeFade(topFade = { topFade }, bottomFade = { bottomFade }, bottomInset = { bottomInset })

/**
 * Fades the receiver's content at its vertical edges, reading the animated band heights only while drawing.
 *
 * With a [backdrop], the bands are painted as a gradient of that colour over the content. When the pixels behind the
 * content are that one opaque colour this is the same image as masking the content, and it needs no offscreen buffer
 * at all. Pass one only where the caller paints that backdrop directly behind the whole viewport. The bands cover the
 * receiver's bounds plus [backdropReach] to each side, which must also be that backdrop: they would paint over
 * anything else there, such as the neighbouring pane of a two-pane layout.
 *
 * Without one, the content is recorded once and the clear middle is drawn straight to the screen; only the bands
 * themselves go through a strip-sized offscreen layer that applies the mask. The layer below carries the scroll
 * container's 30dp shadow overflow and has no state reads in its block (#4708).
 */
internal fun Modifier.verticalEdgeFade(
    topFade: () -> Dp,
    bottomFade: () -> Dp,
    bottomInset: () -> Dp = { 0.dp },
    maxBandFraction: Float = 1f,
    backdrop: (() -> Color)? = null,
    backdropReach: Dp = 0.dp,
): Modifier =
    this
        .graphicsLayer { outsets = SCROLL_LAYER_OUTSETS }
        .then(VerticalEdgeFadeElement(topFade, bottomFade, bottomInset, maxBandFraction, backdrop, backdropReach))

private data class VerticalEdgeFadeElement(
    val topFade: () -> Dp,
    val bottomFade: () -> Dp,
    val bottomInset: () -> Dp,
    val maxBandFraction: Float,
    val backdrop: (() -> Color)?,
    val backdropReach: Dp,
) : ModifierNodeElement<VerticalEdgeFadeNode>() {
    override fun create() =
        VerticalEdgeFadeNode(
            topFade = topFade,
            bottomFade = bottomFade,
            bottomInset = bottomInset,
            maxBandFraction = maxBandFraction,
            backdrop = backdrop,
            backdropReach = backdropReach,
        )

    override fun update(node: VerticalEdgeFadeNode) {
        node.topFade = topFade
        node.bottomFade = bottomFade
        node.bottomInset = bottomInset
        node.maxBandFraction = maxBandFraction
        node.backdrop = backdrop
        node.backdropReach = backdropReach
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "verticalEdgeFade"
    }
}

private class VerticalEdgeFadeNode(
    var topFade: () -> Dp,
    var bottomFade: () -> Dp,
    var bottomInset: () -> Dp,
    var maxBandFraction: Float,
    var backdrop: (() -> Color)?,
    var backdropReach: Dp,
) : Modifier.Node(),
    DrawModifierNode {
    override val shouldAutoInvalidate = false
    private var content: GraphicsLayer? = null
    private val topBrush = BandBrush()
    private val bottomBrush = BandBrush()
    private val mask = MaskBrush()
    private val stripPaint = Paint()

    override fun onDetach() = releaseContent()

    // A recording keeps the child layers it drew alive, so it is dropped as soon as no strip uses it.
    private fun releaseContent() {
        content?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        content = null
    }

    override fun ContentDrawScope.draw() {
        val height = size.height
        val bands =
            if (height > 0f) {
                val top = topFade().toPx()
                verticalEdgeFadeBands(height, top, bottomFade().toPx(), bottomInset().toPx(), maxBandFraction)
            } else {
                null
            }
        if (bands == null || bands.paintsNothing) {
            releaseContent()
            drawContent()
            return
        }
        val color = backdrop?.invoke()
        if (color != null && color.alpha >= 1f) {
            releaseContent()
            drawContent()
            // Whole pixels, as padding lays out the gutter this reach must not leave.
            drawBackdropBands(bands, color, backdropReach.roundToPx().toFloat())
        } else {
            drawMaskedStrips(bands, SCROLL_SHADOW_OUTSET.toPx())
        }
    }

    /**
     * Paints the bands in the backdrop's own colour: content * m + backdrop * (1 - m), as the mask would show it. The
     * clear end is the backdrop at zero alpha, not transparent black, because gradients interpolate unpremultiplied.
     */
    private fun ContentDrawScope.drawBackdropBands(
        bands: VerticalEdgeFadeBands,
        color: Color,
        reach: Float,
    ) {
        val left = -reach
        val width = size.width + 2 * reach
        if (bands.top > 0f) {
            drawRect(
                brush = topBrush.get(color, color.copy(alpha = 0f), 0f, bands.top),
                topLeft = Offset(left, 0f),
                size = Size(width, bands.top),
            )
        }
        // The bottom band and anything under the chrome below it are one rect, the gradient holding the backdrop
        // past its end, so no seam opens where they meet on a fractional pixel. An inset always comes with a band.
        if (bands.bottom > 0f) {
            val start = bands.clear - bands.bottom
            drawRect(
                brush = bottomBrush.get(color.copy(alpha = 0f), color, start, bands.clear),
                topLeft = Offset(left, start),
                size = Size(width, size.height - start),
            )
        }
    }

    /**
     * Draws the clear middle straight from one recording and masks only the bands, in strip-sized layers. Every strip
     * uses the one full-height mask, so its whole-pixel edges can fall anywhere without changing a pixel's alpha.
     */
    private fun ContentDrawScope.drawMaskedStrips(
        bands: VerticalEdgeFadeBands,
        outset: Float,
    ) {
        val brush = mask.get(bands, size.height) ?: return drawContent()
        val layer = content ?: requireGraphicsContext().createGraphicsLayer().also { content = it }
        layer.record { this@drawMaskedStrips.drawContent() }
        val left = -outset
        val right = size.width + outset
        val clearEdge = ceil(bands.clear).coerceAtMost(size.height)
        val topEdge = if (bands.top > 0f) ceil(bands.top).coerceAtMost(clearEdge) else 0f
        val bottomStart = if (bands.bottom > 0f) floor(bands.clear - bands.bottom) else clearEdge
        val bottomEdge = bottomStart.coerceIn(topEdge, clearEdge)
        if (bottomEdge > topEdge) {
            clipRect(left, topEdge, right, bottomEdge) { drawLayer(layer) }
        }
        drawMaskedStrip(layer, Rect(left, 0f, right, topEdge), brush, outset)
        drawMaskedStrip(layer, Rect(left, bottomEdge, right, clearEdge), brush, outset)
    }

    private fun ContentDrawScope.drawMaskedStrip(
        layer: GraphicsLayer,
        strip: Rect,
        mask: Brush,
        bleed: Float,
    ) {
        if (strip.height <= 0f) return
        val canvas = drawContext.canvas
        canvas.saveLayer(strip, stripPaint)
        clipRect(strip.left, strip.top, strip.right, strip.bottom) {
            drawLayer(layer)
            // The mask overhangs the clip, so under a scale or fractional offset no edge pixel keeps partial coverage.
            val cover = strip.inflate(bleed)
            drawRect(brush = mask, topLeft = cover.topLeft, size = cover.size, blendMode = BlendMode.DstIn)
        }
        canvas.restore()
    }
}

/** The full-height mask gradient, rebuilt only when the bands move rather than on every drawn frame. */
private class MaskBrush {
    private var height = Float.NaN
    private var top = Float.NaN
    private var bottom = Float.NaN
    private var clear = Float.NaN
    private var brush: Brush? = null

    fun get(
        bands: VerticalEdgeFadeBands,
        height: Float,
    ): Brush? {
        if (height == this.height && matches(bands)) return brush
        this.height = height
        top = bands.top
        bottom = bands.bottom
        clear = bands.clear
        brush = bands.stops(height)?.let { Brush.verticalGradient(colorStops = it.toTypedArray(), endY = height) }
        return brush
    }

    private fun matches(b: VerticalEdgeFadeBands) = b.top == top && b.bottom == bottom && b.clear == clear
}

/** One edge's gradient, rebuilt only when its colours or extent change rather than on every drawn frame. */
private class BandBrush {
    private var from = Color.Unspecified
    private var to = Color.Unspecified
    private var start = Float.NaN
    private var end = Float.NaN
    private var brush: Brush? = null

    fun get(
        from: Color,
        to: Color,
        start: Float,
        end: Float,
    ): Brush {
        val cached = brush
        if (cached != null && matches(from, to, start, end)) return cached
        this.from = from
        this.to = to
        this.start = start
        this.end = end
        return Brush.verticalGradient(listOf(from, to), startY = start, endY = end).also { brush = it }
    }

    private fun matches(
        from: Color,
        to: Color,
        start: Float,
        end: Float,
    ) = from == this.from && to == this.to && start == this.start && end == this.end
}
