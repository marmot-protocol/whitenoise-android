package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import dev.ipf.whitenoise.android.ui.chats.decodeGlobalSearchState
import dev.ipf.whitenoise.android.ui.chats.encodeGlobalSearchState

private const val SAVED_SEARCH_STATE_INDEX = 6
private const val SAVED_COMPOSER_SETTINGS_INDEX = 7
private const val SAVED_RETURN_TO_DETAILS_INDEX = 8

/**
 * Controller-scoped presentation shared by the shell and its conversation.
 *
 * Details, composer settings and search controls enter Android saved state for configuration recreation.
 * Selection, navigation jobs and backfill remain transient; none enters protocol storage.
 */
internal class ConversationSurfaceState(
    showDetailsInitially: Boolean = false,
    searchInitially: GlobalSearchState = GlobalSearchState(),
    showComposerSettingsInitially: Boolean = false,
    returnToGroupDetailsInitially: Boolean = false,
) {
    val showDetails = mutableStateOf(showDetailsInitially)
    val showComposerSettings = mutableStateOf(showComposerSettingsInitially)

    /**
     * One-shot #4892 return: set only together with revealing the transcript for a profile
     * last-message jump, so Back reopens group details (the Members page if it was open) once.
     * Invariant: never true while [showDetails] is true.
     */
    val returnToGroupDetailsOnBack = mutableStateOf(returnToGroupDetailsInitially)
    val searchOpen = mutableStateOf(searchInitially.isOpen)
    val searchState = mutableStateOf(searchInitially)
    val initialTimelineBackfillNoProgress = mutableStateOf(false)
    val selectedMessages = mutableStateMapOf<String, BatchMessageSelection>()

    /** Selection mode changes only when the first item is selected or the last item is cleared. */
    val hasSelectedMessages by derivedStateOf(structuralEqualityPolicy()) { selectedMessages.isNotEmpty() }
}

/**
 * Saves the details destination together with its owning identity.
 * A bundle restored into another account, chat, or runtime starts at the conversation instead of leaking details.
 */
internal fun conversationSurfaceStateSaver(
    accountRef: String?,
    chatId: String?,
    runtimeGeneration: Int,
): Saver<ConversationSurfaceState, Any> =
    listSaver(
        save = { state ->
            listOf(
                accountRef != null,
                accountRef.orEmpty(),
                chatId != null,
                chatId.orEmpty(),
                runtimeGeneration,
                state.showDetails.value,
                encodeGlobalSearchState(state.searchState.value.copy(isOpen = state.searchOpen.value)),
                state.showComposerSettings.value,
                state.returnToGroupDetailsOnBack.value,
            )
        },
        restore = { saved ->
            val savedAccountRef = (saved[1] as String).takeIf { saved[0] as Boolean }
            val savedChatId = (saved[3] as String).takeIf { saved[2] as Boolean }
            val identityMatches =
                savedAccountRef == accountRef &&
                    savedChatId == chatId &&
                    saved[4] == runtimeGeneration
            val showDetails = identityMatches && saved[5] as Boolean
            ConversationSurfaceState(
                showDetailsInitially = showDetails,
                searchInitially =
                    if (identityMatches && saved.size > SAVED_SEARCH_STATE_INDEX) {
                        decodeGlobalSearchState(saved[SAVED_SEARCH_STATE_INDEX] as String)
                    } else {
                        GlobalSearchState()
                    },
                showComposerSettingsInitially =
                    identityMatches &&
                        saved.size > SAVED_COMPOSER_SETTINGS_INDEX &&
                        saved[SAVED_COMPOSER_SETTINGS_INDEX] as Boolean,
                returnToGroupDetailsInitially =
                    identityMatches &&
                        !showDetails &&
                        saved.size > SAVED_RETURN_TO_DETAILS_INDEX &&
                        saved[SAVED_RETURN_TO_DETAILS_INDEX] as Boolean,
            )
        },
    )

/**
 * Consumes the one-shot #4892 return: reopening group details instead of navigating up from the
 * revealed transcript. True only when a return was pending; the details page it reopens restores
 * itself (including an expanded Members page) from its own saved state.
 */
internal fun ConversationSurfaceState.consumeDetailsReturn(): Boolean {
    if (!returnToGroupDetailsOnBack.value) return false
    returnToGroupDetailsOnBack.value = false
    showDetails.value = true
    return true
}

/** Manual details open from the header supersedes any pending #4892 return. */
internal fun ConversationSurfaceState.openDetailsManually() {
    returnToGroupDetailsOnBack.value = false
    showDetails.value = true
}

/**
 * Owns the saveable conversation presentation for one stable account/chat/runtime tuple.
 * Changing any tuple component prevents a details route from leaking into another conversation.
 */
@Composable
internal fun rememberConversationSurfaceState(
    controllerIdentity: Any?,
    accountRef: String?,
    chatId: String?,
    runtimeGeneration: Int,
): ConversationSurfaceState =
    rememberSaveable(
        controllerIdentity,
        accountRef,
        chatId,
        runtimeGeneration,
        saver = conversationSurfaceStateSaver(accountRef, chatId, runtimeGeneration),
    ) {
        ConversationSurfaceState()
    }
