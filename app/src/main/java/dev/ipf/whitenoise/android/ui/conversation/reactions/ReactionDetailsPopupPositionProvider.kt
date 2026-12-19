package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import dev.ipf.whitenoise.android.state.ReactionParticipant
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.theme.Typography

/** Logical horizontal edge the reaction details popup aligns with before clamping inside the active pane. */
internal enum class ReactionDetailsHorizontalAlignment {
    Start,
    End,
    Center,
}

/** Horizontal clamping bounds and logical edge preference for [ReactionDetailsPopupPositionProvider]. */
@Immutable
internal data class ReactionDetailsHorizontalSpec(
    val marginPx: Int = 0,
    val alignment: ReactionDetailsHorizontalAlignment = ReactionDetailsHorizontalAlignment.Center,
    val paneLeftPx: Int? = null,
    val paneRightPx: Int? = null,
)

/** Maps a message bubble's ownership to the logical edge its reaction details card should align with. */
internal fun reactionDetailsAlignmentForMessage(mine: Boolean): ReactionDetailsHorizontalAlignment =
    if (mine) ReactionDetailsHorizontalAlignment.End else ReactionDetailsHorizontalAlignment.Start

/**
 * Places the reactor card beside the reactions that opened it, the way a dropdown menu opens from its anchor.
 *
 * The anchor is the zero-size host composed just below the reaction summary. Horizontally, the card aligns its
 * logical start, end, or center with [anchorBounds] (mirroring in RTL) and clamps inside the reported conversation
 * pane or window margins. Vertically, the card opens below the anchor when it fits above the safe bottom, flips
 * above the summary (clearing [summaryClearancePx]) when it fits below [topInsetPx], and otherwise centers in the
 * space between them.
 */
internal class ReactionDetailsPopupPositionProvider(
    private val topInsetPx: Int,
    private val bottomInsetPx: Int,
    private val summaryClearancePx: Int,
    private val bottomEdgePx: Int? = null,
    private val horizontalSpec: ReactionDetailsHorizontalSpec = ReactionDetailsHorizontalSpec(),
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val windowBottom = windowSize.height - bottomInsetPx
        val rawLeft = horizontalSpec.paneLeftPx
        val rawRight = horizontalSpec.paneRightPx
        val hasValidPane = rawLeft != null && rawRight != null && rawRight > rawLeft
        val intersectedLeft = if (hasValidPane) rawLeft.coerceIn(0, windowSize.width) else 0
        val intersectedRight = if (hasValidPane) rawRight.coerceIn(0, windowSize.width) else windowSize.width
        val paneLeft = if (intersectedRight > intersectedLeft) intersectedLeft else 0
        val paneRight = if (intersectedRight > intersectedLeft) intersectedRight else windowSize.width
        val minX = (paneLeft + horizontalSpec.marginPx).coerceAtMost(paneRight)
        val maxRight = (paneRight - horizontalSpec.marginPx).coerceAtLeast(minX)
        return IntOffset(
            x =
                reactionDetailsPopupX(
                    anchorLeft = anchorBounds.left,
                    anchorRight = anchorBounds.right,
                    popupWidth = popupContentSize.width,
                    alignment = horizontalSpec.alignment,
                    layoutDirection = layoutDirection,
                    minX = minX,
                    maxRight = maxRight,
                ),
            y =
                reactionDetailsPopupY(
                    anchorTop = anchorBounds.top - summaryClearancePx,
                    anchorBottom = anchorBounds.bottom,
                    popupHeight = popupContentSize.height,
                    minY = topInsetPx,
                    maxBottom = bottomEdgePx?.coerceAtMost(windowBottom) ?: windowBottom,
                ),
        )
    }
}

/**
 * Aligns the popup's logical start, end, or center with the anchor edge, mirroring in RTL and clamping inside
 * `[minX, maxRight]` without throwing when the card is wider than the available band.
 */
@Suppress("LongParameterList")
internal fun reactionDetailsPopupX(
    anchorLeft: Int,
    anchorRight: Int,
    popupWidth: Int,
    alignment: ReactionDetailsHorizontalAlignment,
    layoutDirection: LayoutDirection,
    minX: Int,
    maxRight: Int,
): Int {
    val desired =
        when (alignment) {
            ReactionDetailsHorizontalAlignment.Start ->
                if (layoutDirection == LayoutDirection.Rtl) anchorRight - popupWidth else anchorLeft
            ReactionDetailsHorizontalAlignment.End ->
                if (layoutDirection == LayoutDirection.Rtl) anchorLeft else anchorRight - popupWidth
            ReactionDetailsHorizontalAlignment.Center ->
                ((anchorLeft + anchorRight) - popupWidth) / 2
        }
    val maxX = (maxRight - popupWidth).coerceAtLeast(minX)
    return desired.coerceIn(minX, maxX)
}

/**
 * Below [anchorBottom] if the popup fits above [maxBottom], else above [anchorTop] if it fits between [minY] and
 * [maxBottom], else centered between them, keeping its top at or below [minY] when it is taller than that band.
 */
internal fun reactionDetailsPopupY(
    anchorTop: Int,
    anchorBottom: Int,
    popupHeight: Int,
    minY: Int,
    maxBottom: Int,
): Int {
    val above = anchorTop - popupHeight
    return when {
        anchorBottom + popupHeight <= maxBottom -> anchorBottom
        above >= minY && anchorTop <= maxBottom -> above
        else -> maxOf(minY + (maxBottom - minY - popupHeight) / 2, minY)
    }
}

/**
 * Computes the popup's target width from the compact default, continuous text scaling, and any extra width needed
 * by measured reactor display names, bounded by [availablePaneWidth] and [ReactionDetailsExpandedMaxWidth].
 */
internal fun reactionDetailsCardWidth(
    availablePaneWidth: Dp,
    effectiveTextScale: Float,
    measuredContentWidth: Dp = 0.dp,
): Dp {
    val scaledCompact = ReactionDetailsCompactMaxWidth * effectiveTextScale.coerceAtLeast(1f)
    val desired = maxOf(scaledCompact, measuredContentWidth).coerceAtMost(ReactionDetailsExpandedMaxWidth)
    return desired.coerceAtMost(availablePaneWidth.coerceAtLeast(0.dp))
}

/** Combines in-app typography scaling with system [densityFontScale] so both expand the popup width cleanly. */
internal fun reactionDetailsEffectiveTextScale(
    bodyStyle: TextStyle,
    densityFontScale: Float,
): Float {
    val baseSp = Typography.bodyLarge.fontSize.value
    val appScale = if (bodyStyle.fontSize.isSp && baseSp > 0f) bodyStyle.fontSize.value / baseSp else 1f
    return (appScale * densityFontScale).coerceAtLeast(1f)
}

/** Where the reactor card goes and the bounds it must fit inside so it stays clear of bars and the composer. */
internal class ReactionDetailsPlacement(
    val provider: ReactionDetailsPopupPositionProvider,
    val maxHeight: Dp,
    val maxWidth: Dp,
)

/**
 * Keeps the card inside the system bars, conversation pane horizontal margins, and bottom chrome while clearing
 * [summaryClearance] and sizing up smoothly for scaled text or long reactor names.
 */
@Composable
internal fun rememberReactionDetailsPlacement(
    margin: Dp,
    summaryClearance: Dp,
    horizontalMargin: Dp = ReactionDetailsHorizontalMargin,
    horizontalAlignment: ReactionDetailsHorizontalAlignment = ReactionDetailsHorizontalAlignment.Center,
    measuredContentWidth: Dp = 0.dp,
): ReactionDetailsPlacement {
    val density = LocalDensity.current
    val edge = LocalReactionDetailsBottomEdge.current
    val top = WindowInsets.statusBars.getTop(density) + with(density) { margin.roundToPx() }
    val bottomInset = WindowInsets.navigationBars.getBottom(density) + with(density) { margin.roundToPx() }
    val bottomEdge = edge?.windowY?.minus(with(density) { margin.roundToPx() })
    val paneLeft = edge?.paneLeftPx
    val paneRight = edge?.paneRightPx
    val horizontalMarginPx = with(density) { horizontalMargin.roundToPx() }
    val windowSize = LocalWindowInfo.current.containerSize
    val effectiveTextScale = reactionDetailsEffectiveTextScale(MaterialTheme.typography.bodyLarge, density.fontScale)
    return remember(
        density,
        top,
        bottomInset,
        bottomEdge,
        paneLeft,
        paneRight,
        horizontalMarginPx,
        horizontalAlignment,
        windowSize,
        effectiveTextScale,
        measuredContentWidth,
    ) {
        val provider =
            ReactionDetailsPopupPositionProvider(
                topInsetPx = top,
                bottomInsetPx = bottomInset,
                summaryClearancePx = with(density) { summaryClearance.roundToPx() },
                bottomEdgePx = bottomEdge,
                horizontalSpec =
                    ReactionDetailsHorizontalSpec(
                        marginPx = horizontalMarginPx,
                        alignment = horizontalAlignment,
                        paneLeftPx = paneLeft,
                        paneRightPx = paneRight,
                    ),
            )
        val paneWidthPx =
            if (paneLeft != null && paneRight != null) {
                (paneRight - paneLeft).coerceAtLeast(0)
            } else {
                windowSize.width
            }
        val availablePaneWidth = with(density) { (paneWidthPx - horizontalMarginPx * 2).coerceAtLeast(0).toDp() }
        val maxHeight =
            with(density) { reactionDetailsBandHeight(top, bottomEdge, windowSize.height - bottomInset).toDp() }
        val maxWidth = reactionDetailsCardWidth(availablePaneWidth, effectiveTextScale, measuredContentWidth)
        ReactionDetailsPlacement(provider, maxHeight, maxWidth)
    }
}

private class PeakWidthHolder(
    var width: Dp = 0.dp,
)

/**
 * Measures the widest resolved reactor display name (ignoring abbreviated public-key fallbacks) and retains the
 * monotonic maximum while the sheet stays open so async profile hydration never shrinks the card mid-read.
 */
@Composable
internal fun rememberReactionDetailsMeasuredContentWidth(
    participants: List<ReactionParticipant>,
    appState: WhiteNoiseAppState,
    viewerAccountId: String?,
    viewerAccountRef: String?,
): Dp {
    val bodyStyle = MaterialTheme.typography.bodyLarge
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val peak = remember { PeakWidthHolder() }
    val resolvedNames by remember(participants, viewerAccountId, viewerAccountRef, appState) {
        derivedStateOf {
            participants
                .asSequence()
                .filter { viewerAccountId?.equals(it.sender, ignoreCase = true) != true }
                .mapNotNull { participant ->
                    val displayName = appState.displayNameForAccount(viewerAccountRef, participant.sender)
                    val npub = if (displayName.isNotBlank()) appState.npubForDisplay(participant.sender) else ""
                    displayName.takeIf { it.isNotBlank() && !abbreviatesPublicKey(it, npub) }
                }.distinct()
                .take(MAX_MEASURED_REACTOR_NAMES)
                .toList()
        }
    }
    val currentWidth =
        remember(resolvedNames, bodyStyle, density, textMeasurer) {
            if (peak.width >= ReactionDetailsExpandedMaxWidth) return@remember peak.width
            val maxUsefulPx =
                with(density) { (ReactionDetailsExpandedMaxWidth - ReactionDetailsRowChromeWidth).roundToPx() }
                    .coerceAtLeast(0)
            var widestNamePx = 0
            for (displayName in resolvedNames) {
                val measured = textMeasurer.measure(displayName, style = bodyStyle, softWrap = false, maxLines = 1)
                if (measured.size.width > widestNamePx) widestNamePx = measured.size.width
                if (widestNamePx >= maxUsefulPx) break
            }
            if (widestNamePx == 0) {
                0.dp
            } else {
                with(density) { widestNamePx.toDp() } + ReactionDetailsRowChromeWidth
            }
        }
    if (currentWidth > peak.width) peak.width = currentWidth
    return peak.width
}

/**
 * The height between [top] and the safe bottom: [bottomEdge] when the conversation reports one, capped at
 * [windowBottom]. The card is held to it even when it is short, so it never covers the composer.
 */
internal fun reactionDetailsBandHeight(
    top: Int,
    bottomEdge: Int?,
    windowBottom: Int,
): Int = ((bottomEdge?.coerceAtMost(windowBottom) ?: windowBottom) - top).coerceAtLeast(0)

/** Matches the transcript's horizontal side gutter so edge-aligned cards sit flush with incoming/outgoing bubbles. */
internal val ReactionDetailsHorizontalMargin = 12.dp

/** Default compact width on standard phones, visibly narrower than full-width so bubble alignment reads clearly. */
internal val ReactionDetailsCompactMaxWidth = 264.dp

/** Upper width cap when scaled text or long resolved names expand the card inside the available pane. */
internal val ReactionDetailsExpandedMaxWidth = 360.dp

/** Horizontal chrome inside a participant row (outer padding, row padding, 40 dp avatar, gaps, trailing emoji). */
private val ReactionDetailsRowChromeWidth = 128.dp

/** Bounds text measurement on large group reactions while still covering any visible initial viewport. */
private const val MAX_MEASURED_REACTOR_NAMES = 40
