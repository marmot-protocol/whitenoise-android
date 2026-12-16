@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.chats

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.search.GlobalSearchContentFilterSelection
import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilterChip
import dev.ipf.whitenoise.android.ui.navigation.conversationRouteHeaderMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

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

internal const val CHAT_LIST_SEARCH_MODES_TAG = "global.library.modes"

/** Stable test tag for a mode chip. */
internal fun globalSearchModeTag(kind: GlobalSearchContentKind?): String {
    val name = kind?.name ?: "Messages"
    return "global.library.mode.$name"
}

/** Attachment kinds the prototype's browsing modes cover. */
internal val GLOBAL_SEARCH_ATTACHMENT_KINDS: Set<GlobalSearchContentKind> =
    setOf(
        GlobalSearchContentKind.IMAGES_VIDEO,
        GlobalSearchContentKind.FILES_DOCUMENTS,
        GlobalSearchContentKind.VOICE_AUDIO,
        GlobalSearchContentKind.ANY_ATTACHMENT,
    )

/** True when the content filter narrows the search to attachments only, the prototype's library mode. */
internal fun GlobalSearchState.isBrowsingAttachments(): Boolean =
    contentFilterSelection.isActive && GLOBAL_SEARCH_ATTACHMENT_KINDS.containsAll(contentFilterSelection.selectedKinds)

/**
 * The prototype's mode chips under the search bar: All (messages), Photos & videos, Files, Audio and
 * All attachments. A mode writes the content filter, so the chips and the filter menu stay one state. With
 * [byMe] the row leads with the "By me" quick filter (#3349), which writes the sender filter the same way.
 */
@Composable
internal fun GlobalSearchAttachmentModes(
    state: GlobalSearchState,
    onSelectionChange: (GlobalSearchContentFilterSelection) -> Unit,
    modifier: Modifier = Modifier,
    byMe: GlobalSearchByMe? = null,
) {
    val choices =
        listOf(
            null to R.string.chat_list_search_mode_all,
            GlobalSearchContentKind.IMAGES_VIDEO to R.string.library_photos_videos,
            GlobalSearchContentKind.FILES_DOCUMENTS to R.string.library_files,
            GlobalSearchContentKind.VOICE_AUDIO to R.string.library_audio,
            GlobalSearchContentKind.ANY_ATTACHMENT to R.string.library_all,
        )
    LazyRow(
        modifier = modifier.fillMaxWidth().testTag(CHAT_LIST_SEARCH_MODES_TAG),
        contentPadding = PaddingValues(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        if (byMe != null) {
            item(key = GLOBAL_SEARCH_BY_ME_TAG) {
                val active = state.byMeActive(byMe.selfIdHex)
                GlobalSearchByMeChip(byMe, selected = active)
            }
        }
        items(choices, key = { it.first?.name ?: "Messages" }) { (kind, label) ->
            val selected =
                if (kind == null) {
                    !state.isBrowsingAttachments()
                } else {
                    state.contentFilterSelection.selectedKinds == setOf(kind)
                }
            WhiteNoiseFilterChip(
                selected = selected,
                onClick = {
                    onSelectionChange(GlobalSearchContentFilterSelection(kind?.let { setOf(it) }.orEmpty()))
                },
                label = { Text(stringResource(label)) },
                modifier = Modifier.testTag(globalSearchModeTag(kind)),
            )
        }
    }
}

/** Returns the trimmed first transcript when system recognition succeeds and the text is nonblank. */
internal fun globalSearchVoiceTranscript(result: ActivityResult): String? {
    if (result.resultCode != Activity.RESULT_OK) return null
    return result.data
        ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        ?.firstOrNull()
        ?.trim()
        ?.takeIf { it.isNotBlank() }
}

/** Opens the system recognizer, which handles microphone access, or reports a missing handler. */
internal fun launchGlobalSearchVoiceInput(
    launcher: ActivityResultLauncher<Intent>,
    onUnavailable: () -> Unit,
) {
    val intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
    try {
        launcher.launch(intent)
    } catch (_: ActivityNotFoundException) {
        onUnavailable()
    }
}
