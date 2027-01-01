package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.ui.conversation.media.ReceivedVoiceTranscripts

/**
 * Whether [update] ends this device's membership. A [SelfMembershipFfi.DEVICE_REMOVED] copy counts: this device takes
 * no more sends, while its account stays on the roster through another device. A durable
 * pending leave is provisional even when the record already says LEFT.
 */
internal fun groupStateUpdateRemovesSelf(
    previous: AppGroupRecordFfi,
    update: AppGroupRecordFfi,
): Boolean = !previous.hasSettledDeparture() && update.hasSettledDeparture()

/** Pending LEFT can still resolve to a joined account after cancellation. */
internal fun AppGroupRecordFfi.hasSettledDeparture(): Boolean = selfMembership.hasSettledDeparture(leaveRequestPending)

/** Recognition and cached transcripts end when the group disbands or this device's departure settles. */
internal fun AppGroupRecordFfi.endsVoiceTranscription(): Boolean = isRetired || hasSettledDeparture()

/** The chat-list projection carries the same departure fence as a full group record. */
internal fun ChatListRowFfi.endsVoiceTranscription(): Boolean {
    val departed = selfMembership.hasSettledDeparture(leaveRequestPending)
    return lifecycleState.isRetired || departed
}

/** Synchronizes voice transcription scope with settled row membership. */
internal fun ReceivedVoiceTranscripts.updateGroupMembership(
    accountRef: String?,
    row: ChatListRowFfi,
) {
    if (accountRef == null) return
    val departed = row.endsVoiceTranscription()
    if (departed || row.selfMembership == SelfMembershipFfi.MEMBER) {
        updateGroupMembership(accountRef, row.groupIdHex, departed)
    }
}

private fun SelfMembershipFfi.hasSettledDeparture(leaveRequestPending: Boolean): Boolean =
    isNonMember() && !(this == SelfMembershipFfi.LEFT && leaveRequestPending)

/** Distinguishes an actual eviction from a provisional voluntary departure. */
internal fun SelfMembershipFfi.isGroupEviction(): Boolean =
    when (this) {
        SelfMembershipFfi.REMOVED, SelfMembershipFfi.DEVICE_REMOVED -> true
        SelfMembershipFfi.MEMBER, SelfMembershipFfi.LEFT -> false
    }

/** A readback can rejoin only an active, confirmed group with no outstanding leave request. */
internal fun AppGroupRecordFfi.isJoinedAfterLeave(): Boolean =
    selfMembership == SelfMembershipFfi.MEMBER &&
        !leaveRequestPending &&
        !leaveBlocked &&
        !pendingConfirmation &&
        !isRetired &&
        !disbanding

/** Whether this chat is offered a repair, which an invitation that was not accepted and a chat that ended are not. */
internal val ConversationController.offersChatRepair: Boolean
    get() = hasRepairableCopy && !group.pendingConfirmation && !group.disbanding && !group.isRetired

/**
 * Whether this account still has a copy of the chat that another of its devices could repair. A frozen copy may have
 * no readable member list, so for that one MDK's record decides, unless the user left or was removed.
 */
private val ConversationController.hasRepairableCopy: Boolean
    get() {
        val departed = selfMembership.selfLeft || group.selfMembership.isNonMember()
        return isSelfMember || (group.unrecoverable && !departed && !inviteAcceptanceResolutionPending)
    }
