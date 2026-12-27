package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi

/**
 * The one rule for a chat whose pictures stay with their hosts (#6279): an invitation the user has not answered, a
 * chat the user has left or was removed from, and a chat whose leave still waits for the relays. MDK records a declined
 * invitation as left too. Loading a picture tells its host that this user looked at the chat, together with their
 * network address, so such a chat shows initials instead.
 *
 * MDK's record is the only source. A new invitation to such a chat is unanswered again, and Join ends both. MDK holds
 * the leave of a group's last admin back, and that admin stays a member until they hand the role over or stay. Someone
 * whose device was removed is still in the chat with another one, so [SelfMembershipFfi.DEVICE_REMOVED] withholds
 * nothing.
 */
private fun withholdsPictures(
    pendingConfirmation: Boolean,
    leaveRequestPending: Boolean,
    leaveBlocked: Boolean,
    selfMembership: SelfMembershipFfi,
): Boolean =
    when {
        pendingConfirmation || selfMembership == SelfMembershipFfi.REMOVED -> true
        leaveBlocked -> false
        else -> leaveRequestPending || selfMembership == SelfMembershipFfi.LEFT
    }

/** Whether no picture of this group or its people may be requested for the user. */
internal val AppGroupRecordFfi.withholdsPictures: Boolean
    get() = withholdsPictures(pendingConfirmation, leaveRequestPending, leaveBlocked, selfMembership)

/** Whether no picture of this row's group or its people may be requested for the user. */
internal val ChatListRowFfi.withholdsPictures: Boolean
    get() = withholdsPictures(pendingConfirmation, leaveRequestPending, leaveBlocked, selfMembership)
