package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.canonicalChatListGroupId
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.ChatListSearchFilterAction
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterControlsRow
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTransitions
import dev.ipf.whitenoise.android.ui.chats.rememberGlobalSearchByMe
import dev.ipf.whitenoise.android.ui.chats.toggleGlobalSearchByMe
import dev.ipf.whitenoise.android.ui.group.canEditGroupSettings
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph

/** The conversation scaffold's top bar: the header, its search field and shortcuts, over the playback strip. */
@Composable
@Suppress("FunctionNaming", "LongMethod", "LongParameterList")
internal fun ConversationTopBarSlot(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    batch: ConversationBatchSelection,
    search: ConversationBarSearch,
    chrome: ConversationBarChrome,
    input: ConversationComposerInput,
    headerInputs: ConversationHeaderInputs,
    actions: ConversationBarActions,
) {
    ConversationHeaderFrame(
        header = {
            CompositionLocalProvider(LocalSettingsCardMorph provides chrome.routeMorph) {
                ConversationTopBar(
                    selectionMode = batch.selectionMode,
                    selectedCount = batch.ui.actionItems.size,
                    onCloseSelection = {
                        if (!batch.deleteInFlight) {
                            batch.deleteRetryState = null
                            batch.selectedMessages.clear()
                        }
                    },
                    searchOpen = search.navigationState.searchOpen,
                    searchQuery = search.navigationState.searchQuery,
                    onSearchQueryChange = {
                        search.navigationState.searchJob?.cancel()
                        search.navigationState.searchJob = null
                        search.navigationState.transcriptNavigationJob?.cancel()
                        search.navigationState.targetNavigation.cancel()
                        search.navigationState.targetHighlight.clear()
                        actions.updateSearch { state -> GlobalSearchTransitions.setQuery(state, it) }
                        search.navigationState.searchPinnedMatchId = null
                    },
                    onClearSearch = {
                        search.navigationState.searchJob?.cancel()
                        search.navigationState.searchJob = null
                        search.navigationState.transcriptNavigationJob?.cancel()
                        search.navigationState.targetNavigation.cancel()
                        search.navigationState.targetHighlight.clear()
                        actions.updateSearch { state -> GlobalSearchTransitions.setQuery(state, "") }
                        search.navigationState.searchPinnedMatchId = null
                    },
                    onCloseSearch = headerInputs.closeSearch,
                    onSearchAction = { actions.stepSearchMatch(true) },
                    searchFocusRequester = search.navigationState.searchFocusRequester,
                    searchFilterAction = {
                        ChatListSearchFilterAction(
                            state = headerInputs.searchState,
                            conversationScope = true,
                            onCategory = { category ->
                                actions.updateSearch {
                                    GlobalSearchTransitions.openFilterCategory(it, category)
                                }
                            },
                            onClearAll = { actions.updateSearch(::clearConversationSearchFilters) },
                        )
                    },
                    searchFilterControls = {
                        val byMeLabel = stringResource(R.string.you)
                        dev.ipf.whitenoise.android.ui.chats.GlobalSearchAttachmentModes(
                            state = headerInputs.searchState,
                            onSelectionChange = { selection ->
                                actions.updateSearch { it.copy(contentFilterSelection = selection) }
                            },
                            // By me keeps the chat scope, so the arrows step through my messages here.
                            byMe =
                                rememberGlobalSearchByMe(headerInputs.selfAccountIdHex, byMeLabel) { self ->
                                    actions.updateSearch { toggleGlobalSearchByMe(it, self, byMeLabel) }
                                },
                        )
                        GlobalSearchFilterControlsRow(
                            state = headerInputs.searchState,
                            onRemoveFilter = { chip ->
                                actions.updateSearch { GlobalSearchTransitions.removeFilter(it, chip) }
                            },
                            onClearAll = { actions.updateSearch(::clearConversationSearchFilters) },
                            folderNames = headerInputs.searchControls.folderNames,
                            conversationScope =
                                headerInputs.searchState.chatFilters.singleOrNull()?.takeIf {
                                    canonicalChatListGroupId(it.stableId) ==
                                        canonicalChatListGroupId(headerInputs.chat.id)
                                },
                            onSearchOtherChats = { actions.updateSearch(::broadenConversationSearch) },
                        )
                    },
                    appState = appState,
                    controller = controller,
                    groupTitleCopy = headerInputs.groupTitleCopy,
                    openedAsDmHint = headerInputs.openedAsDmHint,
                    firstFrameAvatar = headerInputs.chat.firstFrameAvatar,
                    freezeRoutePresentation = input.freezeRoutePresentation,
                    openDetailsDescription = headerInputs.openDetailsDescription,
                    onOpenDetails = headerInputs.openDetails,
                    onBack = input.exitConversation,
                    compactHeight = chrome.compactHeight,
                    actions = {
                        ConversationHeaderShortcuts(
                            shortcuts = headerInputs.shortcuts,
                            capacity = it,
                            muteControl = headerInputs.muteControl,
                            onSearch = headerInputs.openSearch,
                            readAloudOn = headerInputs.readAloudOn,
                            onToggleReadAloud = { actions.toggleReadAloud(headerInputs.readAloudOn) },
                            onMembers =
                                if (controller.isDm) {
                                    null
                                } else {
                                    {
                                        headerInputs.openMembersOnDetails = true
                                        headerInputs.openDetails()
                                    }
                                },
                            onAddMembers =
                                if (controller.isDm || !controller.canEditGroupSettings) {
                                    null
                                } else {
                                    {
                                        headerInputs.openAddMemberOnDetails = true
                                        headerInputs.openDetails()
                                    }
                                },
                            agentShortcut = input.agentActivity.headerShortcut { chrome.keyboardController?.hide() },
                        )
                    },
                )
            }
        },
        playbackTransport = headerInputs.playbackTransport,
    )
}
