package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.UnreadCountBadge
import dev.ipf.whitenoise.android.ui.navigation.FloatingControlDisc
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag

private const val JUMP_TO_NEWEST_ICON_ROTATION_DEGREES = 180f

/**
 * The floating arrow that returns the reader to the newest message, badged with the unread count.
 *
 * Its accessibility text announces the jump action followed by the actual unread count, so a screen reader
 * hears "1030 unread messages" even while the badge shows the capped `999+`.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationJumpToNewestButton(
    unreadIncomingCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val jumpToNewestAction = stringResource(R.string.jump_to_newest)
    val unreadCountText =
        if (unreadIncomingCount > 0) {
            pluralStringResource(R.plurals.unread_messages_count, unreadIncomingCount, unreadIncomingCount)
        } else {
            null
        }
    val jumpToNewestLabel = unreadCountText?.let { "$jumpToNewestAction, $it" } ?: jumpToNewestAction

    FloatingControlDisc(
        icon = painterResource(R.drawable.ic_jump_to_edge),
        contentDescription = jumpToNewestLabel,
        onClick = onClick,
        modifier = modifier.performanceTestTag(PerformanceTestTags.JUMP_TO_NEWEST),
        iconModifier = Modifier.graphicsLayer { rotationZ = JUMP_TO_NEWEST_ICON_ROTATION_DEGREES },
        badge =
            if (unreadIncomingCount > 0) {
                {
                    // The shared unread badge. The control's label already speaks the full count, so the badge
                    // is its own node, hidden from accessibility services, and adds nothing to that label.
                    // Content-width and unbounded, so `999+` hangs past the disc at large text instead of clipping.
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .wrapContentWidth(Alignment.End, unbounded = true)
                            .semantics(mergeDescendants = true) { hideFromAccessibility() },
                    ) {
                        UnreadCountBadge(unreadCount = unreadIncomingCount.toULong())
                    }
                }
            } else {
                null
            },
    )
}

/**
 * Whether the jump-to-newest control is offered.
 *
 * The control answers the reader leaving the newest edge, so it follows the coordinator's scroll intent rather than
 * raw geometry. A row inserted at the tail keeps the old newest row anchored for a frame, and the reader's own send
 * spends a few frames revealing it, so the list briefly sits off the newest edge while nobody scrolled. Only a reader
 * scroll or navigation away from the tail moves the coordinator out of tail following, and only then does geometry
 * decide. A window that has not loaded its newest page always offers the control, unless a send is already taking
 * the reader there. A landing the app made on the newest message, such as the beginning of a long incoming reply that
 * is taller than the screen, is not a reader leaving the tail either, so [restingOnPlacedNewest] keeps the control
 * hidden until the reader scrolls.
 */
internal fun conversationJumpToNewestVisible(
    nearBottom: Boolean,
    hasMoreAfterTimeline: Boolean,
    scrollCoordinator: ConversationScrollCoordinator,
    restingOnPlacedNewest: Boolean = false,
): Boolean {
    val revealingSend =
        (scrollCoordinator.mode as? ConversationScrollMode.ProgrammaticJump)?.let {
            it.targetMessageId == null && it.reason == ConversationScrollReason.Send
        } == true
    return when {
        revealingSend -> false
        hasMoreAfterTimeline -> true
        restingOnPlacedNewest -> false
        scrollCoordinator.isFollowingTailThroughPassiveCorrection -> false
        else -> !nearBottom
    }
}
