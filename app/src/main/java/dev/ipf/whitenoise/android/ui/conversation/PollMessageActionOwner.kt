package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.pollCopyText
import dev.ipf.whitenoise.android.core.usesPersistedFailurePresentation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PollVoteQueue
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.canSendWithSeededMembership
import dev.ipf.whitenoise.android.state.presentPollVoteFailure
import dev.ipf.whitenoise.android.state.retainedPollVotes
import dev.ipf.whitenoise.android.state.submitPollSelection

/** Immutable identity captured by one mounted poll's action surface. */
internal data class PollMessageActionOwner(
    val accountRef: String?,
    val groupId: String,
    val messageId: String,
)

/** Consults the bounded current timeline again when dispatching a delayed menu/picker callback. */
internal fun currentPollActionTarget(
    controller: ConversationController,
    owner: PollMessageActionOwner,
    nowSeconds: ULong = (System.currentTimeMillis() / POLL_ACTION_MILLIS_PER_SECOND).toULong(),
): TimelineMessage? {
    val mayAct =
        pollOwnerMayAct(controller, owner) &&
            !MessageProjector.isDeleted(owner.messageId, controller.deletedMessageIds)
    return if (mayAct) {
        val current =
            controller.retainedTimelineItem(owner.messageId)
                ?: controller.timeline.firstOrNull { it.record.messageIdHex == owner.messageId }
        current?.takeIf { pollMessageActionsEligible(it, owner, nowSeconds) }
    } else {
        null
    }
}

private fun pollOwnerMayAct(
    controller: ConversationController,
    owner: PollMessageActionOwner,
): Boolean =
    owner.accountRef != null &&
        controller.acceptsConversationActionOwner(owner.accountRef, owner.groupId) &&
        controller.canSendWithSeededMembership &&
        !controller.group.pendingConfirmation

/** The poll's vote deadline deliberately has no part in message discussion eligibility. */
internal fun pollMessageActionsEligible(
    item: TimelineMessage,
    owner: PollMessageActionOwner,
    nowSeconds: ULong,
): Boolean {
    val projected = item.projected ?: return false
    val matchesTarget =
        item.record.messageIdHex.isNotBlank() &&
            item.record.messageIdHex == owner.messageId &&
            item.record.groupIdHex == owner.groupId
    val livePoll = MessageProjector.isPollKind(item.record.kind) && projected.poll != null && !projected.deleted
    val retained =
        projected.invalidationStatus == null && (item.record.retentionExpiresAt?.let { it > nowSeconds } ?: true)
    // Native poll projections already carry a stable target while relay publication is pending.
    val available =
        item.status == MessageStatus.Sent ||
            item.status == MessageStatus.Received ||
            item.status == MessageStatus.Pending
    return if (!matchesTarget || !livePoll || !retained) false else available
}

/**
 * The poll's readable copy text, read from its current row when Copy is chosen rather than from the mounted bubble.
 * Null once the conversation owner changed, or the poll was deleted, expired, failed or left the loaded window, so
 * neither the bare label nor stale content reaches the clipboard. Copying only reads, so unlike discussion actions it
 * needs no send permission.
 */
internal fun currentPollCopyText(
    controller: ConversationController,
    owner: PollMessageActionOwner,
    copy: MessageTextCopy,
    nowSeconds: ULong = (System.currentTimeMillis() / POLL_ACTION_MILLIS_PER_SECOND).toULong(),
): String? {
    val accountRef = owner.accountRef
    val ownerCurrent = accountRef != null && controller.acceptsConversationActionOwner(accountRef, owner.groupId)
    // Already excludes deleted and locally expired rows, and includes this account's own pending poll.
    val item = if (ownerCurrent) controller.currentActionTimelineItem(owner.messageId) else null
    val projected = item?.projected
    val copyable =
        item != null &&
            projected != null &&
            item.record.groupIdHex == owner.groupId &&
            MessageProjector.isPollKind(item.record.kind) &&
            !usesPersistedFailurePresentation(projected) &&
            (item.record.retentionExpiresAt?.let { it > nowSeconds } ?: true)
    return projected?.poll?.takeIf { copyable }?.let { pollCopyText(it, copy) }
}

private const val POLL_ACTION_MILLIS_PER_SECOND = 1_000L

/**
 * Applies a tap, or a withdrawal when [optionId] is null, to this poll's running vote or the vote its card still
 * [shown]. The process mutation scope sends it, so leaving the chat keeps the newest selection.
 */
internal fun submitOwnedPollVote(
    controller: ConversationController,
    owner: PollMessageActionOwner,
    optionId: String?,
    shown: PollVoteQueue?,
): PollVoteQueue? {
    val poll =
        currentPollActionTarget(controller, owner)
            ?.projected
            ?.poll
            ?.takeIf { pollVoteAllowed(it, controller.clockMillis()) } ?: return shown
    val votes = controller.retainedPollVotes()
    val queue = votes[owner.messageId] ?: shown ?: PollVoteQueue()
    val previous = queue.shownIntent(poll.localSelection)?.selection ?: poll.localSelection
    val replacement = replacementPollSelection(poll, optionId, previous)
    if (replacement != null && queue.offer(replacement, poll.localSelection)) {
        controller.appState.launchMutation {
            votes
                .drain(owner.messageId, queue) { selection ->
                    controller.submitPollSelection(owner.messageId, selection, poll.endsAt) {
                        queue.intent?.selection?.toSet() == selection.toSet()
                    }
                }?.let(controller::presentPollVoteFailure)
        }
    }
    return queue
}
