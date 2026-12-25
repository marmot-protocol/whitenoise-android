package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi

/**
 * The one rule for a chat whose pictures stay with their hosts (#6279): an invitation the user has not answered, and
 * a chat the user has left. MDK records a declined invitation as left too. Loading a picture tells its host that this
 * user looked at the chat, together with their network address, so such a chat shows initials instead.
 *
 * MDK's membership is the only source. A new invitation to a left chat is unanswered again, and Join ends both.
 */
private fun withholdsPictures(
    pendingConfirmation: Boolean,
    selfMembership: SelfMembershipFfi,
): Boolean = pendingConfirmation || selfMembership == SelfMembershipFfi.LEFT

/** Whether no picture of this group or its people may be requested for the user. */
internal val AppGroupRecordFfi.withholdsPictures: Boolean
    get() = withholdsPictures(pendingConfirmation, selfMembership)

/** Whether no picture of this row's group or its people may be requested for the user. */
internal val ChatListRowFfi.withholdsPictures: Boolean
    get() = withholdsPictures(pendingConfirmation, selfMembership)
