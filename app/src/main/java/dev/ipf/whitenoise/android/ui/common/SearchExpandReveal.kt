package dev.ipf.whitenoise.android.ui.common

import android.graphics.Picture
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.draw
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toSize
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

internal const val SEARCH_EXPAND_REVEAL_MILLIS = APP_MOTION_OPEN_MILLIS
internal const val SEARCH_COLLAPSE_MILLIS = APP_MOTION_CLOSE_MILLIS

/** The bubble leaves the icon quickly and settles at full width. */
private val SearchExpandEasing: Easing = AppMotionOpenEasing

/** The closing bubble starts gently and lands in the icon. */
private val SearchCollapseEasing: Easing = AppMotionCloseEasing

/** Share of the collapse, at its end, over which the icon-sized bubble fades out. */
private const val SEARCH_COLLAPSE_FADE = 0.3f

/**
 * Closing half of the search reveal. The open field records an inert picture of its last frame;
 * when search closes, the field leaves composition at once (no focus, IME, Back handler or editable
 * state survives) and [searchCollapseHost] draws that picture shrinking back toward the end edge.
 */
@Stable
internal class SearchCollapse {
    internal var picture: Picture? = null
    internal var fieldInRoot: Offset = Offset.Zero
    internal var fieldSize: Size = Size.Zero
    internal var hostInRoot: Offset = Offset.Zero
    internal var revealProgress: Float = 1f
    internal var revealAlpha: Float = 1f
    internal var closeStartProgress: Float = 1f
    internal var closeStartAlpha: Float = 1f
    internal var resumeFrom: Float? = null
    internal var resumeFromAlpha: Float? = null
    internal var contentKey: Any? = null
    internal var recordedContentKey: Any? = null
    internal var recordedWidth: Int = 0
    internal var recordedHeight: Int = 0
    internal var recordCount: Int = 0
    internal var wasOpen: Boolean = false
    internal var pendingClose: Boolean = false
    internal val progress = Animatable(1f)

    private var animatingClose by mutableStateOf(false)

    /** True while the closed field's picture is shrinking; callers may hold its space until then. */
    val closing: Boolean
        get() = animatingClose || pendingClose

    internal fun canAnimateClose(animationsEnabled: Boolean): Boolean {
        val hasFrame = picture != null && !fieldSize.isEmpty()
        return animationsEnabled && hasFrame
    }

    internal fun currentCloseProgress(): Float = (if (pendingClose) revealProgress else progress.value).coerceIn(0f, 1f)

    /** Returns the rendered opacity for the closing pill, carrying over any partial open alpha. */
    internal fun currentCloseAlpha(): Float {
        val current = currentCloseProgress()
        return searchCollapseAlpha(current, closeStartProgress, closeStartAlpha)
    }

    /** Captures the live open progress and alpha synchronously when search closes to avoid a 1-frame flash. */
    internal fun armPendingClose() {
        closeStartProgress = revealProgress.coerceIn(0f, 1f)
        closeStartAlpha = revealAlpha.coerceIn(0f, 1f)
        pendingClose = true
    }

    /** Captures the live closing progress and alpha when search reopens before collapse finishes. */
    internal fun armReopenFromClose() {
        resumeFrom = currentCloseProgress()
        resumeFromAlpha = currentCloseAlpha()
        pendingClose = false
    }

    internal fun consumeResumeFrom(): Float? = resumeFrom.also { resumeFrom = null }

    /** Consumes and returns the carried closing alpha once for the newly mounted search field. */
    internal fun consumeResumeFromAlpha(): Float? = resumeFromAlpha.also { resumeFromAlpha = null }

    internal fun beginCloseAnimation() {
        animatingClose = true
        pendingClose = false
    }

    internal fun stopCloseAnimation() {
        animatingClose = false
        pendingClose = false
    }

    /** Returns true when dimensions are valid and no inert collapse picture exists yet or content/size changed. */
    internal fun needsRecording(
        contentKey: Any?,
        width: Int,
        height: Int,
    ): Boolean {
        val validSize = width > 0 && height > 0
        val changed = recordedContentKey != contentKey || recordedWidth != width || recordedHeight != height
        return validSize && (picture == null || changed)
    }

    /** Resets close animation state and releases any cached collapse picture. */
    internal fun clear() {
        stopCloseAnimation()
        picture = null
        recordedContentKey = null
        recordedWidth = 0
        recordedHeight = 0
        revealProgress = 1f
        revealAlpha = 1f
        closeStartProgress = 1f
        closeStartAlpha = 1f
        resumeFrom = null
        resumeFromAlpha = null
    }
}

/** Provided by the closest [searchCollapseHost] so the field can record itself for the close. */
internal val LocalSearchCollapse = staticCompositionLocalOf<SearchCollapse?> { null }

/**
 * Remembers the close animation for a search field shown while [open]. With animations off, or if
 * the field never drew, closing is instant.
 */
@Composable
internal fun rememberSearchCollapse(
    open: Boolean,
    animationsEnabled: Boolean = rememberSystemAnimationsEnabled(),
): SearchCollapse {
    val collapse = remember { SearchCollapse() }
    val justClosed = !open && collapse.wasOpen && collapse.canAnimateClose(animationsEnabled)
    val reopenedMidCollapse = open && !collapse.wasOpen && collapse.closing
    if (justClosed) {
        // Arm pending close synchronously before the first post-close layout/draw to avoid a 1-frame flash.
        collapse.armPendingClose()
    } else if (reopenedMidCollapse) {
        collapse.armReopenFromClose()
    }
    SideEffect {
        collapse.wasOpen = open
        if (!open && !justClosed && !collapse.closing) {
            collapse.resumeFrom = null
            collapse.resumeFromAlpha = null
        }
    }
    LaunchedEffect(collapse, open, animationsEnabled) {
        if (open) {
            collapse.stopCloseAnimation()
            return@LaunchedEffect
        }
        if (!collapse.canAnimateClose(animationsEnabled)) {
            collapse.clear()
            return@LaunchedEffect
        }
        if (!collapse.pendingClose) {
            collapse.closeStartProgress = collapse.revealProgress.coerceIn(0f, 1f)
            collapse.closeStartAlpha = collapse.revealAlpha.coerceIn(0f, 1f)
        }
        val start = collapse.closeStartProgress
        collapse.beginCloseAnimation()
        try {
            collapse.progress.snapTo(start)
            val duration = (SEARCH_COLLAPSE_MILLIS * start).roundToInt().coerceAtLeast(1)
            collapse.progress.animateTo(0f, tween(duration, easing = SearchCollapseEasing))
        } finally {
            if (!collapse.wasOpen) collapse.clear() else collapse.stopCloseAnimation()
        }
    }
    return collapse
}

/**
 * Draws the closing search field over this element. Put it on an ancestor that stays composed when
 * the field closes (the top bar or the slot the field sat in), and provide [collapse] through
 * [LocalSearchCollapse] to the field.
 */
internal fun Modifier.searchCollapseHost(collapse: SearchCollapse): Modifier =
    onGloballyPositioned {
        collapse.hostInRoot = it.positionInRoot()
    }.drawWithContent {
        drawContent()
        if (!collapse.closing || collapse.wasOpen) return@drawWithContent
        val picture = collapse.picture ?: return@drawWithContent
        val p = collapse.currentCloseProgress()
        val field = collapse.fieldSize
        val origin = collapse.fieldInRoot - collapse.hostInRoot
        val bubble = searchExpandBubble(field.width, field.height, p, layoutDirection)
        val clip = Path().apply { addRoundRect(RoundRect(bubble, CornerRadius(field.height / 2f))) }
        val alpha = collapse.currentCloseAlpha()
        translate(origin.x, origin.y) {
            clipPath(clip) {
                drawIntoCanvas { canvas ->
                    val layered = alpha < 1f
                    if (layered) canvas.saveLayer(field.toRect(), Paint().apply { this.alpha = alpha })
                    canvas.nativeCanvas.drawPicture(picture)
                    if (layered) canvas.restore()
                }
            }
        }
    }

/**
 * Grows a search field that a search icon just opened out of that icon: the field is drawn as a
 * pill the height of the field, starting icon-sized at the end edge and widening toward the start
 * edge (left in LTR, right in RTL). The field is visible from the first frame, so the icon turns
 * straight into the end of the pill and the rest is uncovered as it widens.
 *
 * This is draw-only. Layout, focus, the IME and semantics see the full-width field from the first
 * frame, so typing during the reveal behaves the same as typing after it. With animations off,
 * the field is shown at full width immediately.
 *
 * Under a [searchCollapseHost], the field also keeps an inert picture of its latest frame so the
 * host can shrink it back into the icon after the field closes. [contentKey] (the query) and field
 * size refresh the picture while steady-state redraws (such as cursor blinks) skip recording.
 * Horizontal scroll offset inside an unchanged long query is not exposed by Material text fields
 * and is accepted as a transient limit of the shrinking pill.
 */
@Composable
internal fun Modifier.searchExpandReveal(
    contentKey: Any? = null,
    animationsEnabled: Boolean = rememberSystemAnimationsEnabled(),
    fixedProgress: Float? = null,
): Modifier {
    val collapse = LocalSearchCollapse.current
    val resumedFrom = remember { collapse?.consumeResumeFrom() }
    val resumedFromAlpha = remember { collapse?.consumeResumeFromAlpha() }
    val startProgress =
        when {
            !animationsEnabled -> 1f
            resumedFrom != null -> resumedFrom
            else -> 0f
        }
    val progress = remember { Animatable(startProgress) }
    LaunchedEffect(animationsEnabled) {
        if (animationsEnabled) {
            val remaining = (1f - progress.value).coerceIn(0f, 1f)
            val duration = (SEARCH_EXPAND_REVEAL_MILLIS * remaining).roundToInt().coerceAtLeast(1)
            progress.animateTo(1f, tween(duration, easing = SearchExpandEasing))
        } else {
            progress.snapTo(1f)
        }
    }
    val positioned =
        if (collapse == null) {
            this
        } else {
            onGloballyPositioned {
                collapse.fieldInRoot = it.positionInRoot()
                collapse.fieldSize = it.size.toSize()
            }
        }
    return positioned.drawWithContent {
        val p = (fixedProgress ?: progress.value).coerceIn(0f, 1f)
        val alpha = searchRevealAlpha(p, resumedFrom, resumedFromAlpha)
        if (collapse != null) {
            collapse.contentKey = contentKey
            collapse.revealProgress = p
            collapse.revealAlpha = alpha
            val width = ceil(size.width).toInt()
            val height = ceil(size.height).toInt()
            if (animationsEnabled && collapse.needsRecording(contentKey, width, height)) {
                recordSearchField(collapse, contentKey, width, height)
            }
        }
        if (p >= 1f) {
            drawContent()
            return@drawWithContent
        }
        val bubble = searchExpandBubble(size.width, size.height, p, layoutDirection)
        val path = Path().apply { addRoundRect(RoundRect(bubble, CornerRadius(size.height / 2f))) }
        clipPath(path) { this@drawWithContent.drawRevealContent(alpha) }
    }
}

private fun ContentDrawScope.drawRevealContent(alpha: Float) {
    if (alpha >= 1f) {
        drawContent()
        return
    }
    drawIntoCanvas { canvas ->
        canvas.saveLayer(size.toRect(), Paint().apply { this.alpha = alpha })
        drawContent()
        canvas.restore()
    }
}

/** Captures one inert [Picture] of the search field only when initial draw, content key, or size requires it. */
private fun ContentDrawScope.recordSearchField(
    collapse: SearchCollapse,
    contentKey: Any?,
    width: Int,
    height: Int,
) {
    val picture = collapse.picture ?: Picture().also { collapse.picture = it }
    val recording = Canvas(picture.beginRecording(width, height))
    draw(this, layoutDirection, recording, size) { this@recordSearchField.drawContent() }
    picture.endRecording()
    collapse.recordedContentKey = contentKey
    collapse.recordedWidth = width
    collapse.recordedHeight = height
    collapse.recordCount++
}

/** The pill drawn at [progress]: icon-sized at the end edge at 0, the whole field at 1. */
internal fun searchExpandBubble(
    width: Float,
    height: Float,
    progress: Float,
    layoutDirection: LayoutDirection,
): Rect {
    val start = min(height, width)
    val bubbleWidth = start + (width - start) * progress
    val left = if (layoutDirection == LayoutDirection.Rtl) 0f else width - bubbleWidth
    return Rect(
        Offset(left, 0f),
        Size(bubbleWidth, height),
    )
}

/** Carries the rendered open alpha into an interrupted early close so Back never flashes dimmer. */
internal fun searchCollapseAlpha(
    progress: Float,
    startProgress: Float,
    startAlpha: Float,
): Float {
    val clampedStart = startProgress.coerceIn(0f, 1f)
    val clampedAlpha = startAlpha.coerceIn(0f, 1f)
    val fadeSpan = min(SEARCH_COLLAPSE_FADE, clampedStart)
    val p = progress.coerceIn(0f, clampedStart)
    return when {
        fadeSpan <= 0f -> 0f
        p >= fadeSpan -> clampedAlpha
        else -> clampedAlpha * (p / fadeSpan)
    }
}

/** Restores opacity smoothly from the live closing alpha when search reopens mid-collapse. */
internal fun searchRevealAlpha(
    progress: Float,
    resumedFrom: Float?,
    resumedFromAlpha: Float?,
): Float {
    val start = resumedFrom?.coerceIn(0f, 1f)
    val startAlpha =
        if (start == null) 1f else (resumedFromAlpha ?: (start / SEARCH_COLLAPSE_FADE)).coerceIn(0f, 1f)
    val end = if (start != null && start < SEARCH_COLLAPSE_FADE) SEARCH_COLLAPSE_FADE else 1f
    val span = if (start != null) end - start else 0f
    return if (start == null || startAlpha >= 1f || span <= 0f) {
        1f
    } else {
        val fraction = ((progress.coerceIn(0f, 1f) - start) / span).coerceIn(0f, 1f)
        startAlpha + (1f - startAlpha) * fraction
    }
}
