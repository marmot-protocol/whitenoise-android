@file:Suppress("MatchingDeclarationName") // Horizontal follow helpers and active-leaf matcher share one file.

package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Width of the edge fade applied to horizontally scrollable code and math blocks. */
internal val MARKDOWN_CODE_OVERFLOW_FADE_WIDTH = 16.dp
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
 * the non-faded viewport `[scrollState.value + fadePx, scrollState.value + viewportWidthPx - fadePx]`.
 * Never fights an active user horizontal drag (`scrollState.isScrollInProgress`).
 */
@Suppress("FunctionNaming")
@Composable
internal fun MarkdownCodeHorizontalFollowEffect(
    scrollState: ScrollState,
    layoutResult: TextLayoutResult?,
    highlight: TtsLeafHighlight?,
    viewportWidthPx: Int,
    fadePx: Float,
) {
    val activeRange = highlight?.word ?: highlight?.sentence
    LaunchedEffect(scrollState, layoutResult, activeRange, viewportWidthPx, fadePx) {
        if (layoutResult == null || activeRange == null) return@LaunchedEffect
        if (scrollState.maxValue <= 0 || scrollState.isScrollInProgress) return@LaunchedEffect
        val (leftPx, rightPx) = codeHighlightHorizontalSpan(layoutResult, activeRange) ?: return@LaunchedEffect
        val targetX =
            codeHorizontalFollowTargetX(
                scrollValuePx = scrollState.value,
                maxValuePx = scrollState.maxValue,
                viewportWidthPx = viewportWidthPx,
                fadePx = fadePx,
                tokenLeftPx = leftPx,
                tokenRightPx = rightPx,
            ) ?: return@LaunchedEffect
        scrollState.animateScrollTo(targetX)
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
 * non-faded viewport `[scrollValuePx + fadePx, scrollValuePx + viewportWidthPx - fadePx]`, or null when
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
    val visibleLeft = scrollValuePx + clearMargin
    val visibleRight = scrollValuePx + viewportWidthPx - clearMargin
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
