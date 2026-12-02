package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationLoadFailureEdge
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.navigation.LocalFloatingDictationClearance
import dev.ipf.whitenoise.android.ui.theme.Dimens

/** The one resting interval between the final timeline row and the composer. */
internal val CONVERSATION_TIMELINE_TAIL_GAP = 8.dp

/**
 * Bottom-aligns underfilled conversations while retaining chronological row
 * spacing. This matches the arrangement a reversed lazy column defaults to, so
 * a short transcript still rests against the composer.
 */
internal val CONVERSATION_TIMELINE_ROW_SPACING = 2.dp

/** Adds to the ordinary row interval for a direct transition between bubble authors. */
internal val CONVERSATION_SENDER_CHANGE_EXTRA_SPACING = Dimens.spaceSm - CONVERSATION_TIMELINE_ROW_SPACING

internal val CONVERSATION_TIMELINE_VERTICAL_ARRANGEMENT =
    Arrangement.spacedBy(CONVERSATION_TIMELINE_ROW_SPACING, Alignment.Bottom)

/**
 * Applies the resting tail gap and the foreground overlap the transcript may paint under, at
 * the content edge where Compose can keep the real final row as the scroll anchor. Temporary
 * notices sit in the conversation's top row, so no bottom clearance exists for them (#3312).
 */
internal fun conversationTimelineContentPadding(
    foregroundOverlap: Dp = 0.dp,
    floatingTailPadding: ConversationFloatingTailPadding? = null,
): PaddingValues {
    val padding = PaddingValues(bottom = CONVERSATION_TIMELINE_TAIL_GAP + foregroundOverlap)
    if (floatingTailPadding == null) return padding
    return object : PaddingValues by padding {
        override fun calculateBottomPadding(): Dp = padding.calculateBottomPadding() + floatingTailPadding.measured
    }
}

/** Keeps the newest row above the capsule while the full native viewport still handles scrolling. */
internal class ConversationFloatingTailPadding(
    private val clearance: Dp,
) {
    var measured by mutableStateOf(0.dp)
        private set

    fun measure(
        viewportHeightPx: Int,
        composerOverlap: Dp,
        density: Density,
    ): Dp =
        with(density) {
            val remaining = viewportHeightPx - (composerOverlap + CONVERSATION_TIMELINE_TAIL_GAP + 48.dp).roundToPx()
            minOf(clearance.roundToPx(), remaining.coerceAtLeast(0)).toDp().also { measured = it }
        }
}

/** A retained outgoing route keeps the padding of its last current composition. */
@Composable
internal fun rememberConversationFloatingTailPadding(): ConversationFloatingTailPadding? {
    val current = LocalControlHandoffEndpointCurrent.current
    val clearance = LocalFloatingDictationClearance.current
    val retained = remember { mutableStateOf(0.dp) }
    SideEffect { if (current) retained.value = clearance }
    val requested = if (current) clearance else retained.value
    return remember(requested) {
        if (requested == 0.dp) null else ConversationFloatingTailPadding(requested)
    }
}

/**
 * Whether the transcript emits its group-recovery card as a list row.
 *
 * The row emission and the structural-row count share this one predicate, so
 * the two cannot disagree the way they did while the card was rendered but
 * left uncounted, which shifted every timeline index by one row.
 */
internal fun ConversationController.conversationGroupRecoveryRowVisible(): Boolean =
    hasVisibleGroupRecoveryCard(
        groupRecoveryStatus,
        groupRecoveryReadFailed,
        groupConvergenceParked,
        commitRefused = groupCommitRefusal.refusedRelays.isNotEmpty(),
    )

/**
 * Counts the rows the reversed transcript emits below its newest message.
 *
 * A reversed lazy column lays its first item out against the physical bottom,
 * so the bottom-edge load failure is emitted before the timeline and every
 * message row sits that many indices further from the bottom.
 */
internal fun conversationTimelineTrailingRowCount(
    hasBottomError: Boolean,
    hasPendingMembership: Boolean = false,
): Int = (if (hasBottomError) 1 else 0) + (if (hasPendingMembership) 1 else 0)

/** Counts the controller's rows currently rendered below its newest message. */
internal fun ConversationController.conversationTrailingRowCount(renderedTimelineSize: Int): Int =
    conversationTimelineTrailingRowCount(
        hasBottomError =
            renderedTimelineSize > 0 &&
                error != null &&
                errorEdge == ConversationLoadFailureEdge.BOTTOM,
        hasPendingMembership = pendingMembershipActivity != null,
    )

/**
 * Resolves the pending membership row, or otherwise the newest message row.
 *
 * Both rows sit at a fixed offset from the list's origin, so following the tail costs one
 * scroll to a fixed index instead of arithmetic over the timeline's length.
 */
internal fun conversationTimelineTailListIndex(
    timelineSize: Int,
    trailingRowCount: Int,
    hasPendingMembership: Boolean = false,
): Int? =
    if (hasPendingMembership) {
        (trailingRowCount - 1).coerceAtLeast(0)
    } else if (timelineSize > 0) {
        trailingRowCount
    } else {
        null
    }

/**
 * Maps a chronological timeline position to its row in the reversed list.
 *
 * The timeline itself stays oldest-first everywhere else, so day separators,
 * sender runs and paging keep reading in chronological order; only the row
 * order handed to the lazy list is inverted.
 */
internal fun conversationTimelineListIndex(
    timelineIndex: Int,
    timelineSize: Int,
    trailingRowCount: Int,
): Int = trailingRowCount + (timelineSize - 1 - timelineIndex)

/** Maps a reversed list row back to its chronological timeline position. */
internal fun conversationTimelineIndexForListIndex(
    listIndex: Int,
    timelineSize: Int,
    trailingRowCount: Int,
): Int = timelineSize - 1 - (listIndex - trailingRowCount)
