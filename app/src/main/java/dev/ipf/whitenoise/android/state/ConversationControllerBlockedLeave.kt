package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ConversationCapabilitiesFfi
import dev.ipf.marmotkit.ConversationParticipationFfi
import dev.ipf.marmotkit.SelfMembershipFfi

/**
 * What MDK last reported about a leave it blocked because this account is the group's last admin. The reports come
 * from the group stream, and from this account's own cancellation. A details read never mentions an outstanding leave,
 * so its silence changes nothing here.
 */
internal enum class BlockedLeave {
    /** No block was reported in this conversation, or its outcome is known. */
    NONE,

    /** The leave is blocked. */
    BLOCKED,

    /** The block is gone and the leave goes on, because the group has another admin again. */
    GOING_ON,

    /** The leave is over, but the members were not read since, so this account may be in the group or out of it. */
    OVER,

    /** MDK accepted the cancellation, but the members were not read since. */
    CANCELLED,
    ;

    /** The state after the group stream delivered [record]. Only a verified member read ends [OVER] and [CANCELLED]. */
    fun reportedBy(record: AppGroupRecordFfi): BlockedLeave =
        when {
            record.selfMembership.isGroupEviction() -> NONE
            this == CANCELLED -> CANCELLED
            record.leaveBlocked -> BLOCKED
            this == NONE -> NONE
            record.leaveRequestPending -> GOING_ON
            else -> OVER
        }

    /**
     * Whether a details read that lists the account as a member proves that it stayed. While MDK still reports the
     * leave, that alone proves nothing: a leave that was never published keeps the account a member, and the details
     * do not mention it. A return from [previous] LEFT does prove it, unless the window still says leaving.
     */
    fun endsWithMemberRead(
        participation: ConversationParticipationFfi?,
        previous: SelfMembershipFfi,
    ): Boolean =
        when (this) {
            NONE -> false
            OVER, CANCELLED -> true
            BLOCKED, GOING_ON ->
                previous == SelfMembershipFfi.LEFT && participation != ConversationParticipationFfi.LEAVING
        }
}

/** What the chat and Chat Info show about a blocked leave. */
internal enum class BlockedLeaveNotice {
    /** No notice. */
    HIDDEN,

    /** The reason with a disabled Cancel leave, until MDK's live window grants the cancellation. */
    CANCEL_WAITING,

    /** The reason with a Cancel leave that works. */
    CANCEL,

    /** Asks for a member read, which is the only thing that is still missing. */
    REFRESH,
}

/**
 * The one rule for the notice. [window] is MDK's answer in the conversation window: its participation is a stored fact
 * and holds from the first window on, while an opening window withholds every permission until MDK has loaded the
 * group. [detailsOffer] is the permission from a details read, which counts only while there is no window.
 *
 * Refresh needs a leave that MDK reported as over or cancelled. A window that still says leaving never shows it.
 */
internal fun blockedLeaveNotice(
    leave: BlockedLeave,
    window: ConversationCapabilitiesFfi?,
    detailsOffer: Boolean,
): BlockedLeaveNotice {
    val participation = window?.participation
    return when {
        leave == BlockedLeave.NONE -> BlockedLeaveNotice.HIDDEN
        leave == BlockedLeave.CANCELLED -> BlockedLeaveNotice.REFRESH
        window?.canCancelLeave == true -> BlockedLeaveNotice.CANCEL
        // MDK already says that this account is out, or that the group is closed.
        participation != null && !participation.isLeavingOrActive() -> BlockedLeaveNotice.HIDDEN
        leave == BlockedLeave.GOING_ON -> BlockedLeaveNotice.HIDDEN
        leave == BlockedLeave.BLOCKED ->
            if (window == null && detailsOffer) BlockedLeaveNotice.CANCEL else BlockedLeaveNotice.CANCEL_WAITING
        participation == ConversationParticipationFfi.LEAVING -> BlockedLeaveNotice.CANCEL_WAITING
        else -> BlockedLeaveNotice.REFRESH
    }
}

/** Whether the account still takes part in the group as far as MDK's window knows. */
private fun ConversationParticipationFfi.isLeavingOrActive(): Boolean =
    this == ConversationParticipationFfi.LEAVING || this == ConversationParticipationFfi.ACTIVE

/** The notice for this conversation right now, the same for the chat and for Chat Info. */
internal val ConversationController.blockedLeaveNotice: BlockedLeaveNotice
    get() = blockedLeaveNotice(blockedLeave, window.capabilities, managementState?.canCancelLeave == true)
