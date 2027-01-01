package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.chatListItemEvicted
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.isRetired

/**
 * Native membership facts keep disband, removal, voluntary leave, pending leave and a removed device distinct.
 * A [SelfMembershipFfi.DEVICE_REMOVED] copy is not a removal of the account, so it never reads as one. Whether a leave
 * is held back is read from the row's group, which already holds the word of the native record that counts.
 */
@StringRes
internal fun chatRowMembershipStatus(
    item: ChatListItem,
    accountIdHex: String?,
): Int? {
    val leaveBlocked = item.group.leaveBlocked
    if (accountIdHex.isNullOrBlank() || (!item.removedFromGroup(accountIdHex) && !item.groupEnding(leaveBlocked))) {
        return null
    }
    return chatRowTerminalGroupStatus(item) ?: when {
        chatListItemEvicted(item) -> R.string.chat_row_removed_description
        item.hasSelfMembership(SelfMembershipFfi.DEVICE_REMOVED) -> R.string.chat_row_device_removed_description
        leaveBlocked -> R.string.group_leave_blocked
        item.hasSelfMembership(SelfMembershipFfi.LEFT) -> R.string.group_system_you_member_left
        item.group.leaveRequestPending || item.projection?.leaveRequestPending == true -> R.string.leaving_chat
        else -> R.string.you_are_no_longer_a_member
    }
}

/** Whether the group is disbanding or gone, or this account's leave is pending or blocked. */
private fun ChatListItem.groupEnding(leaveBlocked: Boolean): Boolean {
    val ending = group.isRetired || group.disbanding
    return ending || group.leaveRequestPending || leaveBlocked
}

/** Whether the group record or its native projection reports this self-membership state. */
private fun ChatListItem.hasSelfMembership(state: SelfMembershipFfi): Boolean =
    group.selfMembership == state ||
        projection?.selfMembership == state

/** Terminal group lifecycle labels retain their original precedence over membership labels. */
@StringRes
private fun chatRowTerminalGroupStatus(item: ChatListItem): Int? =
    when {
        item.group.reinitialized || item.projection?.lifecycleState == GroupLifecycleStateFfi.REINITIALIZED ->
            R.string.group_upgrade_event
        item.group.disbanded || item.projection?.lifecycleState == GroupLifecycleStateFfi.DISBANDED ->
            R.string.conversation_disbanded_notice
        item.group.disbanding || item.projection?.disbanding == true -> R.string.conversation_disbanding_notice
        else -> null
    }

/** The typed native attachment kind determines its existing compact row icon. */
@DrawableRes
internal fun chatRowAttachmentIcon(kind: ChatListAttachmentKindFfi): Int =
    when (kind) {
        ChatListAttachmentKindFfi.PHOTO -> R.drawable.ic_image
        ChatListAttachmentKindFfi.VIDEO -> R.drawable.ic_videocam
        ChatListAttachmentKindFfi.AUDIO -> R.drawable.ic_voice_note
        ChatListAttachmentKindFfi.FILE, ChatListAttachmentKindFfi.MIXED -> R.drawable.ic_description
    }
