package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListConditionFfi
import dev.ipf.marmotkit.ChatListFilterNodeFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** How often a list change re-reads folders that test mute, since a mute can run out without any row changing. */
private const val MUTE_EXPIRY_CATCH_UP_MS = 60_000L

/**
 * One loaded chat without what a plain message changes: its preview, times and unread counts. Every other field stays,
 * also ones MarmotKit adds later, so only a change known to be irrelevant to folders is ignored.
 */
private data class FolderRow(
    val row: ChatListRowFfi?,
    val group: AppGroupRecordFfi,
    val presentation: ConversationPresentationFfi?,
    val hasDraft: Boolean,
    val sending: Boolean,
)

/** What folder rules and badges can depend on among the loaded rows, and which chats are loaded at all. */
private data class FolderInputs(
    val membershipRevision: Long,
    val rows: Map<String, FolderRow>,
)

/** The part of this row that a folder's rule or badge can depend on. */
private fun ChatListItem.folderRow(): FolderRow =
    FolderRow(
        row =
            projection?.copy(
                lastMessage = null,
                unreadCount = 0uL,
                unreadMentionCount = 0uL,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = null,
                lastReadTimelineAt = null,
                activitySortAt = 0uL,
                updatedAt = 0uL,
            ),
        group = group,
        presentation = selectedPresentation,
        hasDraft = selectedPreview is SelectedChatPreviewFfi.Draft,
        sending = projection?.lastMessage?.deliveryState == ChatListMessageDeliveryStateFfi.PENDING,
    )

/** The current [FolderInputs] of the published rows. */
private fun ChatsController.folderInputs(): FolderInputs {
    val rows = (items + archivedItems).associate { it.foldedId to it.folderRow() }
    return FolderInputs(materializedGroupsRevision, rows)
}

/** Whether this folder's native filter tests mute, which also changes with time. */
private fun ChatFolderQuery.testsMute() = ChatListFilterNodeFfi.Condition(ChatListConditionFfi.MUTED) in filter

/**
 * Reads the folders in [queries] for [account] now, and again whenever something they can depend on changes, until
 * cancelled. A message that changes no such field starts no read.
 */
internal suspend fun ChatsController.keepFoldersCurrent(
    account: String?,
    queries: Map<String, ChatFolderQuery>,
) {
    folderMembership.refresh(account, queries)
    if (account == null || queries.isEmpty()) return
    val testsMute = queries.values.any { it.testsMute() }
    coroutineScope {
        launch { offWindowChanges().collect { folderMembership.refresh(account, queries) } }
        var inputs = folderInputs()
        var readAt = SystemClock.elapsedRealtime()
        snapshotFlow { items to archivedItems }.collect {
            val latest = folderInputs()
            val now = SystemClock.elapsedRealtime()
            if (latest != inputs || (testsMute && now - readAt >= MUTE_EXPIRY_CATCH_UP_MS)) {
                inputs = latest
                readAt = now
                folderMembership.refresh(account, queries)
            }
        }
    }
}
