package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.navigation.conversationRouteHeaderMotion

/** The chat screen's top bar: the selection bar or the search header, over the recovery controls. */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming")
internal fun ChatsTopBarSlot(
    inputs: ChatListTopBarInputs,
    actions: ChatsScreenActions,
) {
    val connectivityState = rememberChatListConnectivityState(inputs.appState, inputs.controller)
    Column(Modifier.conversationRouteHeaderMotion()) {
        if (inputs.selectionMode) {
            ChatListSelectionBar(onClose = actions::clearChatSelection)
        } else {
            ChatListSearchHeader(inputs, connectivityState)
        }
        inputs.stateBatch.RecoveryControls()
    }
}

/** The account, search and filter header, with the attachment modes under it while search is open. */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming")
private fun ChatListSearchHeader(
    inputs: ChatListTopBarInputs,
    connectivityState: ConnectivityBannerState,
) {
    val appState = inputs.appState
    val searchOpen = inputs.searchOpen
    val globalSearchState = inputs.globalSearchState
    val onGlobalSearchStateChange = inputs.onGlobalSearchStateChange
    val voiceSearchLauncher = inputs.voiceSearchLauncher
    val selfLabel = inputs.selfLabel
    ChatListTopBar(
        appState = appState,
        accountSheets = inputs.accountSheets,
        retainedAccountAvatars = inputs.retainedAccountAvatars,
        searchOpen = searchOpen,
        searchQuery = inputs.searchQuery,
        searchFocusRequester = inputs.searchFocusRequester,
        onSearchQueryChange = { query ->
            onGlobalSearchStateChange { state -> GlobalSearchTransitions.setQuery(state, query) }
        },
        onSearchOpen = {
            onGlobalSearchStateChange(GlobalSearchTransitions::openSearch)
        },
        onSearchClose = {
            onGlobalSearchStateChange(GlobalSearchTransitions::closeSearch)
        },
        onSwitchAccount = inputs.switchAccount,
        onSwitchToAccount = inputs.onQuickSwitchToAccount,
        onMic = {
            launchGlobalSearchVoiceInput(voiceSearchLauncher) {
                appState.present(R.string.chat_list_voice_unavailable)
            }
        },
        onOpenSettings = inputs.onOpenSettings,
        connectivityState = connectivityState,
        searchFilterState = globalSearchState,
        onSearchFilterCategory = { category ->
            onGlobalSearchStateChange { state ->
                GlobalSearchTransitions.openFilterCategory(state, category)
            }
        },
        onClearSearchFilters = {
            onGlobalSearchStateChange(GlobalSearchTransitions::clearAllFilters)
        },
    )
    if (searchOpen) {
        GlobalSearchAttachmentModes(
            state = globalSearchState,
            onSelectionChange = { selection ->
                onGlobalSearchStateChange { state ->
                    GlobalSearchTransitions.setContentFilterSelection(state, selection)
                }
            },
            byMe =
                rememberGlobalSearchByMe(inputs.controller.boundAccountIdHex(), selfLabel) { self ->
                    onGlobalSearchStateChange { toggleGlobalSearchByMe(it, self, selfLabel) }
                },
        )
    }
}
