package dev.ipf.whitenoise.android.ui.settings

import android.graphics.Picture
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.isSpecified
import dev.ipf.whitenoise.android.ui.theme.connectedRowBorderPath
import kotlin.math.min

/** Caches the fixed-header clip mask for one transition batch so outgoing frames keep one Skia path generation. */
internal class SettingsPageHeaderMaskCache {
    private var mask: Path? = null
    private var size: Size = Size.Zero

    /** Clears the cached mask when the measured body coverage changes. */
    fun invalidate() {
        mask = null
    }

    /** Returns the cached header mask for [hostSize], building it once against [bodyCoverage]. */
    fun forSize(
        hostSize: Size,
        bodyCoverage: Path,
    ): Path {
        mask?.takeIf { size == hostSize }?.let { return it }
        return Path()
            .apply {
                addRect(Rect(Offset.Zero, hostSize))
                op(this, bodyCoverage, PathOperation.Difference)
            }.also {
                mask = it
                size = hostSize
            }
    }
}

/** Returns [backplate] when opaque and matching every contour fill, allowing scrim-based body fades. */
internal fun uniformOpaqueBackplate(
    backplate: Color,
    contours: List<SettingsContour>,
): Color =
    if (backplate.alpha >= 1f && contours.all { !it.fill.isSpecified || it.fill == backplate }) {
        backplate
    } else {
        Color.Unspecified
    }

/** Computes the outgoing frozen-body backdrop for this morph's active [leaving] frame and [bodyCoverage]. */
@Suppress("LongParameterList")
internal fun SettingsPageMorph.outgoingBackdrop(
    incomingBodyVisible: Boolean,
    interiors: Path,
    header: Path,
    host: Rect,
    hostSize: Size,
    uniformBackplate: Color,
): Color {
    val frame = leaving ?: return Color.Unspecified
    val clipTop = (maxOf(frame.bodyTop, bodyTop) - host.top).coerceAtLeast(0f)
    return outgoingSettingsBodyBackdrop(
        incomingBodyVisible,
        interiors,
        header,
        bodyCoverage,
        clipTop,
        hostSize,
        uniformBackplate,
    )
}

/**
 * Returns [uniformBackplate] for the outgoing frozen body only when the outgoing region below
 * [clipTop] does not overlap the live [header] mask already painted on the canvas.
 */
@Suppress("LongParameterList")
internal fun outgoingSettingsBodyBackdrop(
    incomingBodyVisible: Boolean,
    interiors: Path,
    header: Path,
    bodyCoverage: Path,
    clipTop: Float,
    hostSize: Size,
    uniformBackplate: Color,
): Color {
    if (incomingBodyVisible || !uniformBackplate.isSpecified || bodyCoverage.isEmpty) return Color.Unspecified
    val belowHeader = Path().apply { addRect(Rect(0f, clipTop, hostSize.width, hostSize.height)) }
    val activeOutgoing = Path().apply { op(interiors, belowHeader, PathOperation.Intersect) }
    val overlap = Path().apply { op(activeOutgoing, header, PathOperation.Intersect) }
    return if (overlap.isEmpty) uniformBackplate else Color.Unspecified
}

private const val SEAM_PIXEL_OFFSET = 0.5f

/** Frozen activation metadata; this is presentation data, never a navigation owner. */
internal data class SettingsRouteEndpoint(
    val key: Any,
    val destination: Any,
    val bounds: Rect,
    val corners: RoundRect,
    val fill: Color,
    val outline: Color,
    val first: Boolean,
    val last: Boolean,
    val seam: Color = outline,
    val visibleBounds: Rect = bounds,
    val strokeWidth: Float = 1f,
    val viewportToken: Any? = null,
    val rtl: Boolean = false,
)

internal data class ReturnTarget(
    val point: Offset,
    val groupKey: Int?,
    val childGroupKey: Int? = null,
    val unoutlinedOrigin: Rect? = null,
)

internal data class PresentedFrame(
    val picture: Picture,
    val contours: List<SettingsContour>,
    val body: Path,
    val bodyTop: Float,
    val host: Rect,
    val inputs: Any?,
    val width: Int = 0,
    val height: Int = 0,
    val nativeFrameVersion: Int = 0,
    val snapshotGeneration: Long = 0L,
    val drawReads: Set<Any> = emptySet(),
)

// Derived only from reports and route context; child animation is sampled separately.
internal data class NativeFrame(
    val host: Rect,
    val contours: List<SettingsContour>?,
)

// Keys identify native groups only; transition correspondence belongs to the measured pair batch.
@Suppress("LongMethod", "ReturnCount")
internal fun SettingsPageMorph.buildNativeContours(host: Rect): List<SettingsContour>? {
    val groups =
        destinations.entries
            .filter { it.value.outline.isSpecified }
            .distinctBy { it.value.bounds }
            .sortedWith(compareBy({ it.value.bounds.top }, { it.value.bounds.left }))
    val saved = routeGroupKeys.getOrPut(target) { mutableMapOf() }
    nextGroupKey = maxOf(nextGroupKey, (sourceContours.maxOfOrNull { it.key } ?: 0) + 1)
    return orderedSettingsContours(
        groups.mapIndexed { index, (token, endpoint) ->
            val occurrence = groups.take(index).count { it.value.key == endpoint.key }
            val key = saved.getOrPut(endpoint.key to occurrence) { nextGroupKey++ }
            val nativeRows = rows[token]?.values.orEmpty().sortedBy { it.bounds.top }
            SettingsContour(
                endpoint.bounds,
                endpoint.corners,
                viewports[endpoint.viewportToken] ?: host,
                endpoint.outline,
                endpoint.strokeWidth,
                nativeRows.filterNot { it.last }.map { row ->
                    val inset = row.strokeWidth / 2f
                    val seamY = row.bounds.bottom - SEAM_PIXEL_OFFSET
                    SettingsContourSeam(
                        Offset(row.bounds.left + inset, seamY),
                        Offset(row.bounds.right - inset, seamY),
                        row.seam,
                    )
                },
                nativeRows.map { SettingsNativeRow(it.bounds, it.corners, it.first, it.last) },
                key = key,
                destination = endpoint.destination,
                fill = endpoint.fill,
                rtl = endpoint.rtl,
            )
        },
    )
}

/** Native group interiors only: no header replay and no travelling cell-sized crop. */
internal fun nativeBodyMask(
    contours: List<SettingsContour>,
    host: Rect,
): Path =
    Path().apply {
        contours.forEach { contour ->
            val visible = contour.bounds.intersect(contour.viewport).intersect(host)
            if (!visible.isEmpty) addRect(visible.translate(-host.topLeft))
        }
    }

/** Cached per native frame, never sampled from pixels or rebuilt for animation progress. */
internal fun nativeChromeMask(
    contours: List<SettingsContour>,
    host: Rect,
): Path {
    val result = android.graphics.Path()
    val paint =
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style =
                android.graphics.Paint.Style.STROKE
        }

    fun add(
        chrome: android.graphics.Path,
        path: Path,
        width: Float,
    ) {
        paint.strokeWidth = width + 2f // one physical AA pixel on each side of the actual stroke
        val filled = android.graphics.Path()
        paint.getFillPath(path.asAndroidPath(), filled)
        chrome.addPath(filled)
    }
    contours.forEach { contour ->
        val viewport = contour.viewport.intersect(host).translate(-host.topLeft)
        if (viewport.isEmpty) return@forEach
        val chrome = android.graphics.Path()
        val pieces = contour.rows.ifEmpty { listOf(SettingsNativeRow(contour.bounds, contour.corners, true, true)) }
        pieces.forEach { row ->
            add(
                chrome,
                connectedRowBorderPath(
                    row.bounds.translate(-host.topLeft),
                    row.corners,
                    row.first,
                    row.last,
                    contour.width,
                ),
                contour.width,
            )
        }
        contour.seams.forEach { seam ->
            add(
                chrome,
                Path().apply {
                    moveTo(seam.start.x - host.left, seam.start.y - host.top)
                    lineTo(seam.end.x - host.left, seam.end.y - host.top)
                },
                seam.width,
            )
        }
        // Native strokes outside the list never existed in the page picture: leave that ink alone.
        val clip =
            android.graphics.Path().apply {
                addRect(
                    viewport.left,
                    viewport.top,
                    viewport.right,
                    viewport.bottom,
                    android.graphics.Path.Direction.CW,
                )
            }
        chrome.op(clip, android.graphics.Path.Op.INTERSECT)
        result.op(chrome, android.graphics.Path.Op.UNION)
    }
    return result.asComposePath()
}

/** Paints one animated Settings group border and its internal seams clipped to its viewport. */
internal fun DrawScope.drawContinuousContour(
    contour: SettingsContour,
    host: Rect,
) {
    if (contour.bounds.isEmpty || contour.width <= 0f) return
    val bounds = contour.bounds.translate(-host.topLeft)
    val width = min(contour.width, min(bounds.width, bounds.height))

    val clip = contour.viewport.intersect(host).translate(-host.topLeft)
    clipPath(Path().apply { addRect(clip) }) {
        val chrome = connectedRowBorderPath(bounds, contour.corners, true, true, width)
        contour.seams.forEach { seam ->
            if (seam.start != seam.end) {
                if (seam.color == contour.color && min(seam.width, width) == width) {
                    chrome.moveTo(seam.start.x - host.left, seam.start.y - host.top)
                    chrome.lineTo(seam.end.x - host.left, seam.end.y - host.top)
                } else {
                    drawLine(
                        seam.color,
                        seam.start - host.topLeft,
                        seam.end - host.topLeft,
                        strokeWidth = min(seam.width, width),
                    )
                }
            }
        }
        // One coverage owner for coincident native-weight structural edges and the exterior.
        drawPath(chrome, contour.color, style = Stroke(width))
    }
}

/** Returns whether [point] in screen coordinates falls inside this contour's visible viewport and rounded bounds. */
internal fun SettingsContour.containsClippedPoint(point: Offset): Boolean {
    val inViewport = viewport.contains(point)
    return inViewport && bounds.containsRoundRectPoint(point, corners)
}

/**
 * Returns whether [screenPoint] lands on an entering outlined group not yet uncovered by its moving
 * contour at [time], or on an unoutlined body region before [SettingsPageMorph.unoutlinedBodyIsVisible].
 */
internal fun SettingsPageMorph.isOutlinedBodyPointClipped(
    screenPoint: Offset,
    time: Float,
): Boolean {
    val targets = targetContours ?: return true
    if (targets.none { it.containsClippedPoint(screenPoint) }) {
        return !unoutlinedBodyIsVisible(time, borderlessEntry = targets.isEmpty() && leaving == null)
    }
    return renderedContours(time).none { it.containsClippedPoint(screenPoint) }
}

internal fun Rect.validIn(host: Rect): Boolean =
    listOf(left, top, right, bottom).all { it.isFinite() } &&
        !isEmpty &&
        !host.isEmpty &&
        left >= host.left &&
        top >= host.top &&
        right <= host.right &&
        bottom <= host.bottom
