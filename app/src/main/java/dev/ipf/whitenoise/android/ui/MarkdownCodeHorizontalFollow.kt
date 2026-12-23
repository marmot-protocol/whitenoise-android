@file:Suppress("MatchingDeclarationName") // Horizontal follow helpers and active-leaf matcher share one file.

package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.theme.Dimens
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Width of the edge fade applied to horizontally scrollable code and math blocks. */
internal val MARKDOWN_CODE_OVERFLOW_FADE_WIDTH = 16.dp

/** Horizontal whitespace that pans with the code text. */
internal val MARKDOWN_CODE_CONTENT_INSET = Dimens.spaceMd

private const val MAX_CODE_FOLLOW_MARGIN_DIVISOR = 4f

/**
 * Optional capability implemented by projection-backed highlight resolvers to answer whether
 * the active TTS sentence touches any leaf under one of [pathPrefixes] (such as a collapsed `<details>` body).
 */
internal interface TtsActiveLeafPrefixMatcher {
    /** True when the active spoken sentence contains a source leaf matching any prefix in [pathPrefixes]. */
    fun hasActiveLeafUnder(pathPrefixes: List<String>): Boolean
}

/**
 * Keeps the active TTS word or sentence inside a horizontally scrollable code/math block visible within
 * the clear part of the viewport, including the first or last edge once its fade is gone.
 * Never fights an active user horizontal drag, and waits for an in-progress programmatic pan to settle
 * before revealing the latest target so rapid updates never strand the final word off-screen.
 */
@Suppress("FunctionNaming")
@Composable
internal fun MarkdownCodeHorizontalFollowEffect(
    scrollState: ScrollState,
    layoutResult: TextLayoutResult?,
    highlight: TtsLeafHighlight?,
    viewportWidthPx: Int,
    fadePx: Float,
    contentInsetPx: Int = 0,
) {
    val activeRange = highlight?.word ?: highlight?.sentence
    val latestManualScroll = rememberManualHorizontalScrollActive(scrollState)
    LaunchedEffect(
        scrollState,
        scrollState.maxValue,
        layoutResult,
        activeRange,
        viewportWidthPx,
        fadePx,
        contentInsetPx,
    ) {
        if (layoutResult == null || activeRange == null || scrollState.maxValue <= 0) return@LaunchedEffect
        if (latestManualScroll.value) return@LaunchedEffect
        if (!awaitHorizontalScrollSettle(scrollState, latestManualScroll::value)) return@LaunchedEffect
        val (leftPx, rightPx) = codeHighlightHorizontalSpan(layoutResult, activeRange) ?: return@LaunchedEffect
        val targetX =
            codeHorizontalFollowTargetX(
                scrollValuePx = scrollState.value,
                maxValuePx = scrollState.maxValue,
                viewportWidthPx = viewportWidthPx,
                fadePx = fadePx,
                tokenLeftPx = leftPx + contentInsetPx,
                tokenRightPx = rightPx + contentInsetPx,
            ) ?: return@LaunchedEffect
        scrollState.animateScrollTo(targetX)
    }
}

@Composable
private fun rememberManualHorizontalScrollActive(scrollState: ScrollState): State<Boolean> {
    val isDragged by scrollState.interactionSource.collectIsDraggedAsState()
    val latestIsDragged = rememberUpdatedState(isDragged)
    var manualScrollInProgress by remember(scrollState) { mutableStateOf(false) }
    LaunchedEffect(scrollState) {
        snapshotFlow { latestIsDragged.value to scrollState.isScrollInProgress }.collect { (dragged, scrolling) ->
            when {
                dragged -> manualScrollInProgress = true
                !scrolling -> manualScrollInProgress = false
            }
        }
    }
    return rememberUpdatedState(isDragged || manualScrollInProgress)
}

private suspend fun awaitHorizontalScrollSettle(
    scrollState: ScrollState,
    isManualScrollActive: () -> Boolean,
): Boolean {
    if (!scrollState.isScrollInProgress) return true
    val settled =
        snapshotFlow { isManualScrollActive() to scrollState.isScrollInProgress }
            .first { (manual, scrolling) -> manual || !scrolling }
    return !settled.first
}

/**
 * Coordinates horizontal TTS follow and post-scroll coordinate reporting for a wide code/math block.
 * Returns a [TtsSentenceLayoutReporter] wrapper that captures live coordinates while keeping
 * `Modifier.horizontalScroll` directly on the text leaf for semantics and selection parity.
 */
@Composable
internal fun rememberMarkdownCodeHorizontalFollowReporter(
    scrollState: ScrollState,
    leafId: String,
    text: String,
    layoutResult: TextLayoutResult?,
    viewportWidthPx: Int,
): TtsSentenceLayoutReporter? {
    val highlightResolver = LocalTtsLeafHighlightResolver.current
    val highlight = remember(highlightResolver, leafId, text) { highlightResolver?.invoke(leafId, text) }
    val density = LocalDensity.current
    val fadePx = with(density) { MARKDOWN_CODE_OVERFLOW_FADE_WIDTH.toPx() }
    val contentInsetPx = with(density) { MARKDOWN_CODE_CONTENT_INSET.roundToPx() }
    var leafCoordinates by remember(leafId, text) { mutableStateOf<LayoutCoordinates?>(null) }
    val outerReporter = LocalTtsSentenceLayoutReporter.current
    MarkdownCodeHorizontalFollowEffect(scrollState, layoutResult, highlight, viewportWidthPx, fadePx, contentInsetPx)
    observeCodeHorizontalScrollCoordinates(scrollState, leafId, text, layoutResult, leafCoordinates)
    return rememberCapturingSentenceReporter(outerReporter) { leafCoordinates = it }
}

/**
 * Re-reports live coordinates to [LocalTtsSentenceLayoutReporter] after horizontal code-block scroll
 * placement changes, because `Modifier.horizontalScroll` translates its inner coordinator on the same
 * `LayoutNode` without re-invoking `onGloballyPositioned`.
 */
@Composable
private fun observeCodeHorizontalScrollCoordinates(
    scrollState: ScrollState,
    leafId: String,
    text: String,
    layoutResult: TextLayoutResult?,
    coordinates: LayoutCoordinates?,
) {
    val reporter = LocalTtsSentenceLayoutReporter.current ?: return
    val latestLayout = rememberUpdatedState(layoutResult)
    val latestCoordinates = rememberUpdatedState(coordinates)
    LaunchedEffect(scrollState, reporter, leafId, text) {
        snapshotFlow { scrollState.value }
            .drop(1)
            .collectLatest {
                withFrameNanos { }
                withFrameNanos { }
                val measured = latestLayout.value
                val placed = latestCoordinates.value?.takeIf { it.isAttached }
                if (measured != null && placed != null) {
                    reporter(leafId, text, measured, placed)
                }
            }
    }
}

/** Captures the latest reported [LayoutCoordinates] while forwarding reports to [outerReporter]. */
@Composable
private fun rememberCapturingSentenceReporter(
    outerReporter: TtsSentenceLayoutReporter?,
    onCoordinates: (LayoutCoordinates?) -> Unit,
): TtsSentenceLayoutReporter? {
    val latestOnCoordinates = rememberUpdatedState(onCoordinates)
    return remember(outerReporter) {
        outerReporter?.let { reporter ->
            { id, rendered, layout, coordinates ->
                latestOnCoordinates.value(coordinates)
                reporter(id, rendered, layout, coordinates)
            }
        }
    }
}

/**
 * Computes the horizontal pixel span (`left`..`right`) for the active highlight [range] on its first
 * rendered line inside [layoutResult], or null when the text or range is empty.
 */
internal fun codeHighlightHorizontalSpan(
    layoutResult: TextLayoutResult,
    range: IntRange,
): Pair<Float, Float>? {
    val textLength = layoutResult.layoutInput.text.length
    if (textLength <= 0 || range.isEmpty()) return null
    val start = range.first.coerceIn(0, textLength - 1)
    val clampedEnd = range.last.coerceIn(start, textLength - 1)
    val startLine = layoutResult.getLineForOffset(start)
    val endLine = layoutResult.getLineForOffset(clampedEnd)
    val effectiveEnd =
        if (endLine == startLine) {
            clampedEnd
        } else {
            (layoutResult.getLineEnd(startLine, visibleEnd = true) - 1).coerceIn(start, clampedEnd)
        }
    val startBox = layoutResult.getBoundingBox(start)
    val endBox = layoutResult.getBoundingBox(effectiveEnd)
    return min(startBox.left, endBox.left) to max(startBox.right, endBox.right)
}

/**
 * Computes a target horizontal scroll offset that keeps [tokenLeftPx]..[tokenRightPx] inside the
 * viewport, with clearance only on edges that still fade, or null when
 * the token is already comfortably visible or no scroll is needed.
 */
@Suppress("LongParameterList", "ReturnCount")
internal fun codeHorizontalFollowTargetX(
    scrollValuePx: Int,
    maxValuePx: Int,
    viewportWidthPx: Int,
    fadePx: Float,
    tokenLeftPx: Float,
    tokenRightPx: Float,
): Int? {
    if (maxValuePx <= 0 || viewportWidthPx <= 0 || tokenRightPx <= tokenLeftPx) return null
    val clearMargin = min(fadePx.coerceAtLeast(0f), viewportWidthPx / MAX_CODE_FOLLOW_MARGIN_DIVISOR)
    val visibleLeft = scrollValuePx + if (scrollValuePx > 0) clearMargin else 0f
    val visibleRight = scrollValuePx + viewportWidthPx - if (scrollValuePx < maxValuePx) clearMargin else 0f
    if (tokenLeftPx >= visibleLeft && tokenRightPx <= visibleRight) return null
    val target = (tokenLeftPx - clearMargin).roundToInt().coerceIn(0, maxValuePx)
    return target.takeUnless { it == scrollValuePx }
}

/** Computes the rendered block-path prefixes owned by a multi-block HTML `<details>` body. */
internal fun detailsBlockActiveLeafPrefixes(
    contentPathPrefix: String,
    contentSourceIndexOffset: Int,
    blockCount: Int,
): List<String> =
    List(blockCount) { index ->
        markdownRenderedBlockPath(
            pathPrefix = contentPathPrefix,
            sourceIndexOffset = contentSourceIndexOffset,
            relativeSourceIndex = index,
        )
    }

/** Masks just the scroll viewport's text edges, retaining the caller's background in every theme. */
internal fun Modifier.codeOverflowFade(scrollState: ScrollState): Modifier =
    if (scrollState.maxValue == 0) {
        this
    } else {
        graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
            drawContent()
            val width = minOf(MARKDOWN_CODE_OVERFLOW_FADE_WIDTH.toPx(), size.width / 2f)
            if (scrollState.canScrollBackward) {
                drawRect(
                    brush = Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), endX = width),
                    blendMode = BlendMode.DstIn,
                )
            }
            if (scrollState.canScrollForward) {
                drawRect(
                    brush =
                        Brush.horizontalGradient(
                            listOf(Color.Black, Color.Transparent),
                            startX = size.width - width,
                            endX = size.width,
                        ),
                    blendMode = BlendMode.DstIn,
                )
            }
        }
    }
