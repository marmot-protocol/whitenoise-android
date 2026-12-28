package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.whitenoise.android.core.ChatListSearchIndex
import dev.ipf.whitenoise.android.core.ChatListSearchSections
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.core.projectChatListSearchSections
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.rememberMessageTextCopy

/**
 * Projects the loaded chat-list window into search sections once per result dataset. Last messages match in the
 * current language, and a language change projects again. [measured] records the search as a host performance attempt
 * when no complete account scope answers it, and any failure is recorded on that attempt and rethrown.
 */
@Composable
@Suppress("TooGenericExceptionCaught")
internal fun rememberWindowChatSearchSections(
    appState: WhiteNoiseAppState,
    scopedSourceList: List<ChatListItem>,
    trimmedQuery: String,
    normalizedSearchQuery: String,
    effectiveFolderChatIds: Set<String>?,
    groupTitleCopy: GroupTitleCopy,
    profileRev: Any,
    messageSearchConstraints: MessageSearchConstraints?,
    measured: Boolean,
): ChatListSearchSections<ChatListItem> {
    val messageCopy = rememberMessageTextCopy()
    // Titles and previews don't depend on the query, so further keys only compare with them.
    val index =
        remember(appState, scopedSourceList, groupTitleCopy, messageCopy, profileRev) {
            ChatListSearchIndex({ scopedSourceList }, appState, groupTitleCopy, messageCopy)
        }
    // Keyed on the normalized query: whitespace and case-only edits change
    // nothing the filter can see, so they must not re-run the O(n) pass.
    return remember(
        scopedSourceList,
        normalizedSearchQuery,
        effectiveFolderChatIds,
        groupTitleCopy,
        messageCopy,
        profileRev,
        messageSearchConstraints,
    ) {
        val attempt =
            if (measured) {
                appState.beginHostPerformance(HostPerformanceOperationFfi.CONVERSATION_SEARCH)
            } else {
                null
            }
        try {
            projectChatListSearchSections(
                index = index,
                rawQuery = trimmedQuery,
                folderChatIds = effectiveFolderChatIds,
                messageOnly = messageSearchConstraints != null,
            ).also { attempt?.success() }
        } catch (throwable: Throwable) {
            attempt?.failure()
            throw throwable
        }
    }
}
