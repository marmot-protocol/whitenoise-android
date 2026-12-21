package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.canonicalChatListGroupId
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchAccountScope
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchChatFilter
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterCategory
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterOptions
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterScope
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFolderOption
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTransitions
import dev.ipf.whitenoise.android.ui.chats.SearchFolderContext
import dev.ipf.whitenoise.android.ui.chats.applyGlobalSearchChatScope
import dev.ipf.whitenoise.android.ui.chats.chatFolderDisplayName
import dev.ipf.whitenoise.android.ui.chats.globalSearchScopedChats
import dev.ipf.whitenoise.android.ui.chats.needsChatOrSenderOptions
import dev.ipf.whitenoise.android.ui.chats.rememberGlobalSearchFilterOptions
import dev.ipf.whitenoise.android.ui.chats.rememberSearchFolderContext
import dev.ipf.whitenoise.android.ui.chats.restrictToChatIds

/** Seeds one removable chat filter within the conversation's actual account/runtime ownership. */
internal fun conversationSearchPreset(
    accountRef: String?,
    runtimeGeneration: Int,
    chatId: String,
    title: String,
): GlobalSearchState =
    GlobalSearchState(
        isOpen = true,
        accountScopeToken = GlobalSearchAccountScope.from(accountRef, runtimeGeneration).encodeToken(),
        chatFilters = setOf(GlobalSearchChatFilter(canonicalChatListGroupId(chatId), title)),
    )

/** A single explicitly selected chat keeps its exhaustive navigator; broader scopes use the existing list. */
internal fun keepsConversationSearchNavigator(
    state: GlobalSearchState,
    chatId: String,
): Boolean {
    val selectedChats = state.chatFilters.map { canonicalChatListGroupId(it.stableId) }.toSet()
    return selectedChats == setOf(canonicalChatListGroupId(chatId))
}

internal data class ConversationSearchControls(
    val options: GlobalSearchFilterOptions,
    val folderNames: Map<String, String>,
    val includesConversation: Boolean,
)

private val CLOSED_CONVERSATION_SEARCH_CONTROLS =
    ConversationSearchControls(GlobalSearchFilterOptions(), emptyMap(), includesConversation = true)

private data class ConversationSearchLists(
    val choices: List<ChatListItem>,
    val scoped: List<ChatListItem>,
    val folderOptions: List<GlobalSearchFolderOption>,
    val folderNames: Map<String, String>,
)

/** Memoizes conversation-scoped chat lists and folder labels for an open in-chat search. */
@Composable
private fun rememberConversationSearchLists(
    ownedController: ChatsController?,
    folders: SearchFolderContext,
    chat: ChatListItem,
    state: GlobalSearchState,
): ConversationSearchLists {
    val activeItems = ownedController?.items.orEmpty()
    val archivedItems = ownedController?.archivedItems.orEmpty()
    // A notification can open a valid conversation before the list projects it.
    val source =
        remember(activeItems, archivedItems, chat) {
            (activeItems + archivedItems + chat).distinctBy { it.id }
        }
    val folderIds =
        remember(state.folderFilters, folders) {
            state.folderFilters.takeIf { it.isNotEmpty() }?.flatMapTo(mutableSetOf()) { folders.resolveChatIds(it) }
        }
    val choices =
        remember(source, state.chatTypeFilters, folderIds) {
            restrictToChatIds(applyGlobalSearchChatScope(source, state.chatTypeFilters, emptySet()), folderIds)
        }
    val scoped =
        remember(source, state.chatTypeFilters, state.chatFilters, folderIds) {
            globalSearchScopedChats(source, state, folderIds)
        }
    val rawFolderOptions = folders.folders.map { GlobalSearchFolderOption(it.id, chatFolderDisplayName(it)) }
    val folderOptions = remember(rawFolderOptions) { rawFolderOptions }
    val folderNames = remember(folderOptions) { folderOptions.associate { it.id to it.name } }
    return ConversationSearchLists(choices, scoped, folderOptions, folderNames)
}

/**
 * Reuses home pickers and membership resolution, bound to the conversation's actual account.
 * Returns immediately while search is closed so the conversation screen skips folder projections
 * and avoids subscribing to global profile revisions.
 */
@Composable
internal fun rememberConversationSearchControls(
    appState: WhiteNoiseAppState,
    chatsController: ChatsController?,
    chat: ChatListItem,
    accountRef: String?,
    selfId: String?,
    titleCopy: GroupTitleCopy,
    state: GlobalSearchState,
): ConversationSearchControls {
    if (!state.isOpen) return CLOSED_CONVERSATION_SEARCH_CONTROLS
    val ownedController = chatsController?.takeIf { it.boundAccountRef == accountRef && accountRef != null }
    val folders =
        if (ownedController != null) {
            rememberSearchFolderContext(appState, ownedController, titleCopy, accountRef = accountRef)
        } else {
            SearchFolderContext(emptyList()) { emptySet() }
        }
    val lists = rememberConversationSearchLists(ownedController, folders, chat, state)
    val needsOptions = state.needsChatOrSenderOptions() && needsConversationSearchFilterOptions(state, chat.id)
    LaunchedEffect(ownedController, needsOptions, lists.scoped) {
        if (needsOptions) ownedController?.requestMemberSnapshots(lists.scoped.map { it.group.groupIdHex })
    }
    val options =
        rememberGlobalSearchFilterOptions(
            appState = appState,
            scope =
                GlobalSearchFilterScope(
                    folders = lists.folderOptions,
                    chatChoices = lists.choices,
                    senderChats = lists.scoped,
                    titleCopy = titleCopy,
                    selfId = selfId,
                    selfLabel = stringResource(R.string.you),
                    accountRef = accountRef,
                    accountScope = state.accountScopeToken,
                ),
            enabled = needsOptions,
            state = state.takeIf { needsOptions },
        )
    val includesConversation =
        remember(lists.scoped, chat.id) {
            val targetId = canonicalChatListGroupId(chat.id)
            lists.scoped.any { canonicalChatListGroupId(it.id) == targetId }
        }
    return ConversationSearchControls(options, lists.folderNames, includesConversation)
}

/** Clear is a filter operation; the conversation's explicit scope remains selected. */
internal fun clearConversationSearchFilters(state: GlobalSearchState): GlobalSearchState =
    GlobalSearchTransitions.clearAllFilters(state).copy(chatFilters = state.chatFilters)

/** Plain in-chat search holds only this chat preset, skipping all-chat options until a picker or extra filter opens. */
internal fun needsConversationSearchFilterOptions(
    state: GlobalSearchState,
    chatId: String,
): Boolean {
    val pickerOpen =
        state.openFilterCategory == GlobalSearchFilterCategory.Chat ||
            state.openFilterCategory == GlobalSearchFilterCategory.Sender
    return pickerOpen || state.senderFilters.isNotEmpty() || !keepsConversationSearchNavigator(state, chatId)
}

/** Only this explicit action changes the conversation search to account-wide local search. */
internal fun broadenConversationSearch(state: GlobalSearchState): GlobalSearchState =
    state.copy(
        openFilterCategory = null,
        folderFilters = emptySet(),
        chatTypeFilters = emptySet(),
        chatFilters = emptySet(),
    )
