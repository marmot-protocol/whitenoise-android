package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.whitenoise.android.core.AccountChatTitles
import dev.ipf.whitenoise.android.core.ChatListSearchIndex
import dev.ipf.whitenoise.android.core.ChatListSearchSections
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.core.projectChatListSearchSections
import dev.ipf.whitenoise.android.state.ChatFolderSort
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.rememberMessageTextCopy

/**
 * The profile revision that titles prepared for the chat list depend on, or [Unit] for the plain list, whose rows
 * track their own. An open search keeps it while its field is empty, so clearing the field keeps the prepared titles.
 */
internal fun WhiteNoiseAppState.preparedTitleRevision(
    searchOpen: Boolean,
    searchActive: Boolean,
    folderSort: ChatFolderSort?,
): Any = if (searchOpen || searchActive || folderSort == ChatFolderSort.NAME) profileRevisionForCompose else Unit

/**
 * Projects [controller]'s loaded chats into search sections once per result dataset. Last messages match in the
 * current language, and a language change projects again. [measured] records the search as a host performance attempt
 * when no complete account scope answers it, and any failure is recorded on that attempt and rethrown.
 */
@Composable
@Suppress("TooGenericExceptionCaught")
internal fun rememberWindowChatSearchSections(
    controller: ChatsController,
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
    val appState = controller.appState
    // The list can still hold the previous account's chats while a switch settles; their names are that account's.
    val accountRef = controller.boundAccountRef ?: appState.activeAccountRef
    val generation = appState.runtimeGeneration
    // Titles and previews don't depend on the query, so further keys only compare with them.
    val index =
        remember(appState, accountRef, generation, scopedSourceList, groupTitleCopy, messageCopy, profileRev) {
            val titles = AccountChatTitles(appState, accountRef, generation, groupTitleCopy)
            ChatListSearchIndex({ scopedSourceList }, titles, messageCopy)
        }
    // Keyed on the normalized query: whitespace and case-only edits change
    // nothing the filter can see, so they must not re-run the O(n) pass.
    return remember(
        index,
        normalizedSearchQuery,
        effectiveFolderChatIds,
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
            ).also {
                attempt?.success()
                index.requestMissingNames(trimmedQuery)
            }
        } catch (throwable: Throwable) {
            attempt?.failure()
            throw throwable
        }
    }
}
