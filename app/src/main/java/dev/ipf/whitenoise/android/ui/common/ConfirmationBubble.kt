package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.CheckCircle
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

private const val BUBBLE_ENTER_MILLIS = 180
private const val BUBBLE_EXIT_MILLIS = 140
private const val COMPACT_INFORMATION_OVERLAY_MAX_CHARS = 24
private val BubbleAnchorVerticalPadding = 8.dp

/**
 * True when this notice uses the compact [AnchoredConfirmationBubble] presentation (#5094).
 * Only short, single-line Information notices without detail use the compact pill; longer recovery instructions
 * stay in the full-width measured banner so they are never truncated by the pill's three-line cap.
 */
internal fun TransientNotice.rendersAsAnchoredOverlay(
    overlayInformation: Boolean,
    context: Context? = null,
): Boolean =
    kind.canShowBubble(overlayInformation, hasDetail = detail != null) {
        context?.let(title::resolve) ?: (title as? AppText.Plain)?.value
    }

/** Both screen and media hosts keep long recovery instructions out of the three-line bubble. */
internal inline fun TransientNoticeKind.canShowBubble(
    overlayInformation: Boolean,
    hasDetail: Boolean,
    title: () -> String?,
): Boolean =
    when {
        this == TransientNoticeKind.Confirmation -> true
        !overlayInformation || this != TransientNoticeKind.Information || hasDetail -> false
        else -> {
            val resolved = title()?.trim()
            resolved != null &&
                '\n' !in resolved &&
                resolved.codePointCount(0, resolved.length) <= COMPACT_INFORMATION_OVERLAY_MAX_CHARS
        }
    }

/**
 * Anchors a visual-only bubble. Supplying [informationBottomOverlap] reserves space for the Information pill
 * when the transcript's clear height is short. The overlap is the part of the transcript behind the composer.
 */
@Composable
@Suppress("FunctionNaming")
internal fun AnchoredConfirmationBubble(
    notice: TransientNotice?,
    modifier: Modifier = Modifier,
    informationBottomOverlap: Dp? = null,
) {
    val motion = rememberSystemAnimationsEnabled()
    val lastVisibleKind = remember { mutableStateOf<TransientNoticeKind?>(null) }
    if (informationBottomOverlap != null && notice != null) {
        // AnimatedContent can still draw the pill after dismissal, even if the entry was interrupted.
        SideEffect { lastVisibleKind.value = notice.kind }
    }
    val bodyLineHeight = MaterialTheme.typography.bodyMedium.lineHeight
    Layout(
        content = {
            Box(modifier, contentAlignment = Alignment.TopCenter) {
                if (motion) {
                    AnimatedContent(
                        targetState = notice,
                        contentKey = { it != null },
                        contentAlignment = Alignment.TopCenter,
                        transitionSpec = {
                            (
                                fadeIn(tween(BUBBLE_ENTER_MILLIS, easing = AppMotionOpenEasing)) +
                                    scaleIn(
                                        tween(BUBBLE_ENTER_MILLIS, easing = AppMotionOpenEasing),
                                        initialScale = 0.94f,
                                    )
                            ).togetherWith(
                                fadeOut(tween(BUBBLE_EXIT_MILLIS, easing = AppMotionCloseEasing)) +
                                    scaleOut(
                                        tween(BUBBLE_EXIT_MILLIS, easing = AppMotionCloseEasing),
                                        targetScale = 0.97f,
                                    ),
                            ).using(null)
                        },
                        label = "confirmation bubble",
                    ) { shown ->
                        if (shown != null) key(shown.id) { BubbleNotice(shown, current = shown === notice) }
                    }
                } else if (notice != null) {
                    key(notice.id) { BubbleNotice(notice, current = true) }
                }
            }
        },
    ) { measurables, constraints ->
        val bubble = measurables.singleOrNull()?.measure(constraints.copy(minWidth = 0, minHeight = 0))
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else bubble?.width ?: 0
        val reserve =
            informationBottomOverlap != null &&
                (notice?.kind ?: lastVisibleKind.value) == TransientNoticeKind.Information &&
                constraints.leavesShortTranscript(
                    bubbleHeight = bubble?.height ?: 0,
                    minimumHeight = (bodyLineHeight * 2).roundToPx() + informationBottomOverlap.roundToPx(),
                )
        if (reserve && bubble != null) {
            // Give the transcript the transparent anchor gaps too when vertical space is scarce.
            val anchorPadding = BubbleAnchorVerticalPadding.roundToPx().coerceAtMost(bubble.height / 2)
            layout(width, bubble.height - 2 * anchorPadding) {
                bubble.placeRelative((width - bubble.width) / 2, -anchorPadding)
            }
        } else {
            layout(width, 0) { bubble?.placeRelative((width - bubble.width) / 2, 0) }
        }
    }
}

/** Checks the remaining height after the pill is measured, including any composer overlap. */
private fun Constraints.leavesShortTranscript(
    bubbleHeight: Int,
    minimumHeight: Int,
): Boolean = hasBoundedHeight && bubbleHeight > 0 && maxHeight - bubbleHeight < minimumHeight

/** Only the currently owned pill announces its text while the outgoing pill fades. */
@Composable
@Suppress("FunctionNaming")
private fun BubbleNotice(
    notice: TransientNotice,
    current: Boolean,
) {
    val context = LocalContext.current
    val tag = if (notice.conversation == null) GLOBAL_TRANSIENT_NOTICE_TAG else CONVERSATION_TRANSIENT_NOTICE_TAG
    ConfirmationBubble(
        title = notice.title.resolve(context),
        modifier =
            Modifier.padding(horizontal = 12.dp, vertical = BubbleAnchorVerticalPadding).then(
                if (current) {
                    Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }.testTag(tag)
                } else {
                    Modifier.clearAndSetSemantics {}
                },
            ),
        detail = notice.detail?.resolve(context),
        kind = notice.kind,
    )
}

/** The same compact surface is used by the active app screen and full-screen media hosts. */
@Composable
@Suppress("FunctionNaming")
internal fun ConfirmationBubble(
    title: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    kind: TransientNoticeKind,
) {
    val shape = RoundedCornerShape(Radii.lg)
    val outline = amoledOutlineBorder()
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.inverseOnSurface) {
        // Keep the overlay visual only. Material Surface itself participates in touch hit testing.
        Row(
            modifier =
                modifier
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.inverseSurface)
                    .then(if (outline != null) Modifier.border(outline, shape) else Modifier)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (kind == TransientNoticeKind.Information) {
                Icon(painterResource(R.drawable.ic_info), contentDescription = null, modifier = Modifier.size(16.dp))
            } else {
                Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
            }
            Column {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                detail?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
