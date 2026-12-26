package dev.ipf.whitenoise.android.state

/**
 * MDK's answer on whether this account's blocked leave can be cancelled. The conversation window reads the leave
 * itself and stays current while the chat is open, so its answer wins. The details snapshot is asked only before the
 * first window arrives.
 */
internal val ConversationController.offersLeaveCancellation: Boolean
    get() = window.capabilities?.canCancelLeave ?: (managementState?.canCancelLeave == true)

/**
 * The newest group record no longer carries the blocked leave this conversation saw. Either the block cleared, or the
 * record came from a details read, which leaves the leave out.
 */
internal val ConversationController.blockedLeaveLeftRecord: Boolean
    get() = observedBlockedLeave && !group.leaveRequestPending

/** The record lost the leave and MDK's window does not say that the block still stands. */
internal val ConversationController.blockedLeaveMayHaveCleared: Boolean
    get() = blockedLeaveLeftRecord && window.capabilities?.canCancelLeave != true
