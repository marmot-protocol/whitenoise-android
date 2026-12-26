package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.core.withholdsPictures
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Chats the user is leaving, from the tap until MDK has answered. MDK records the leave only after it has checked and
 * synchronized the group, and none of the chat's pictures is requested in between (#6279).
 */
internal class LeavingChats {
    private val lock = Any()
    private var running by mutableStateOf<Map<Pair<String?, String>, Int>>(emptyMap())

    /** Whether the user is leaving [groupIdHex] of [accountRef] right now. */
    fun contains(
        accountRef: String?,
        groupIdHex: String,
    ): Boolean = running.isNotEmpty() && key(accountRef, groupIdHex) in running

    /** Counts [change] more running leaves of one chat, because handing over the admin role runs a leave of its own. */
    fun count(
        accountRef: String?,
        groupIdHex: String,
        change: Int,
    ) = synchronized(lock) {
        val key = key(accountRef, groupIdHex)
        Snapshot.withMutableSnapshot {
            val left = (running[key] ?: 0) + change
            running = if (left > 0) running + (key to left) else running - key
        }
    }

    /** Group IDs compare in any letter case. */
    private fun key(
        accountRef: String?,
        groupIdHex: String,
    ) = accountRef to groupIdHex.lowercase(Locale.ROOT)
}

/**
 * Runs [leave] for a chat of [accountRef] while none of the chat's pictures is requested. MDK answers before its
 * streams report the leave, and it keeps a request that no relay took, so the chat adopts MDK's own row first.
 */
internal suspend fun <T> WhiteNoiseAppState.whileLeaving(
    accountRef: String?,
    groupIdHex: String,
    page: ConversationController? = null,
    leave: suspend () -> T,
): T {
    val leaving = attachedChatList.leavingChats
    leaving.count(accountRef, groupIdHex, 1)
    try {
        return leave()
    } finally {
        try {
            withContext(NonCancellable) { adoptRecordedLeave(accountRef, groupIdHex, page) }
        } finally {
            leaving.count(accountRef, groupIdHex, -1)
        }
    }
}

/** [whileLeaving] for a chat of this list. */
internal suspend fun <T> ChatsController.whileLeaving(
    groupIdHex: String,
    leave: suspend () -> T,
): T = appState.whileLeaving(boundAccountRef, groupIdHex, leave = leave)

/** Leaves the chat this page shows, under its mutation lock and [whileLeaving]. */
internal suspend fun ConversationController.leavingThisChat(leave: suspend () -> Boolean): Boolean =
    withMutationLockResult(false) { appState.whileLeaving(boundAccountRef, group.groupIdHex, this, leave) }

/**
 * Shows a leave MDK has recorded in the chat list and on the open [page]. An unreadable row changes nothing. A chat
 * outside the loaded list only has its group record changed, because its row belongs to another part of the list.
 */
private suspend fun WhiteNoiseAppState.adoptRecordedLeave(
    accountRef: String?,
    groupIdHex: String,
    page: ConversationController?,
) {
    val account = accountRef ?: return
    val row =
        runCatchingCancellable { marmotIoIfAvailable { chatListRow(account, groupIdHex) } }
            .getOrNull()
            ?.takeIf { it.withholdsPictures } ?: return
    attachedChatList.forAccount(account)?.let { chats ->
        if (chats.containsGroup(groupIdHex)) chats.foldDeparture(row) else chats.foldRecordedLeave(row)
    }
    page?.adoptLeave(account, row)
}

/**
 * Withholds the pictures of a chat that MDK has deleted on this device or does not know (#6279). No row or record is
 * left that could report it, and what the list and an open page still hold would let a waiting download through.
 */
internal fun WhiteNoiseAppState.withholdDeletedChatPictures(
    account: String,
    groupIdHex: String,
) {
    attachedChatList.answering.forAccount(account)?.let { list ->
        list.chatRowsByGroup.withholdDeleted(list.chatRowKey(groupIdHex))
    }
    conversationControllers
        .snapshot()
        .filter { it.matchesConversation(account, groupIdHex) }
        .forEach { it.selfMembership.chatDeleted = true }
}

/** Folds MDK's [row] of a chat the user leaves into the list and into the group record. */
internal fun ChatsController.foldDeparture(row: ChatListRowFfi) {
    foldChatRow(row)
    foldRecordedLeave(row)
}

/** Folds the leave of [row] into the group record, which reports it on a stream of its own. */
private fun ChatsController.foldRecordedLeave(row: ChatListRowFfi) {
    val record = groupRecordsById[row.groupIdHex]?.takeIf { row.withholdsPictures } ?: return
    foldGroup(record.withLeaveOf(row), invalidateMembers = false, fromSubscription = false)
}

/** Applies [row]'s leave to the open page like the group update that will report it. */
private fun ConversationController.adoptLeave(
    account: String,
    row: ChatListRowFfi,
) {
    val previous = group
    group = previous.withLeaveOf(row)
    selfMembership.stays = false
    appState.releaseEvictedCapture(account, previous, group)
    if (groupStateUpdateRemovesSelf(previous, group)) markActiveAccountRemovedFromMembers(account)
}

/**
 * MDK's answer to a change of a group, as long as its streams have not reported it: with the leave request of [known],
 * the group as MDK last reported it, and with its departure. MDK answers a change with the record it keeps in memory.
 * That one leaves the request out, and it can still call the user a member after they left (#6279).
 */
internal fun AppGroupRecordFfi.keepingDepartureOf(known: AppGroupRecordFfi?): AppGroupRecordFfi {
    if (known == null) return this
    val membership = selfMembership.takeIf { it.isNonMember() } ?: known.selfMembership
    return withLeaveOf(known).copy(selfMembership = membership)
}

/** This group with the leave request of [known], which is another record of the same group. */
internal fun AppGroupRecordFfi.withLeaveOf(known: AppGroupRecordFfi): AppGroupRecordFfi =
    copy(
        leaveRequestPending = known.leaveRequestPending,
        leaveRequestedAtMs = known.leaveRequestedAtMs,
        leaveBlocked = known.leaveBlocked,
    )

/** This group with the membership and the leave request that [row] reports. */
internal fun AppGroupRecordFfi.withLeaveOf(row: ChatListRowFfi): AppGroupRecordFfi =
    copy(
        selfMembership = row.selfMembership,
        pendingConfirmation = row.pendingConfirmation,
        leaveRequestPending = row.leaveRequestPending,
        leaveRequestedAtMs = row.leaveRequestedAtMs,
        leaveBlocked = row.leaveBlocked,
    )
