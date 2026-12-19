package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import dev.ipf.whitenoise.android.ui.chats.decodeGlobalSearchState
import dev.ipf.whitenoise.android.ui.chats.encodeGlobalSearchState

/** The shell-owned conversation surface for row-local viewers. */
internal val LocalConversationSurfaceState = staticCompositionLocalOf<ConversationSurfaceState?> { null }

private const val SAVED_SEARCH_STATE_INDEX = 6
private const val SAVED_COMPOSER_SETTINGS_INDEX = 7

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
) {
    /** Changes synchronously when a new viewer or a settings transition takes ownership. */
    var navigationRevision by mutableLongStateOf(0L)
        private set

    val showDetails = settingsVisibility(showDetailsInitially)
    val showComposerSettings = settingsVisibility(showComposerSettingsInitially)
    val searchOpen = mutableStateOf(searchInitially.isOpen)
    val searchState = mutableStateOf(searchInitially)
    val initialTimelineBackfillNoProgress = mutableStateOf(false)
    val selectedMessages = mutableStateMapOf<String, BatchMessageSelection>()

    /** Selection mode changes only when the first item is selected or the last item is cleared. */
    val hasSelectedMessages by derivedStateOf(structuralEqualityPolicy()) { selectedMessages.isNotEmpty() }

    /** A newly opened viewer supersedes deferred actions in the other pane. */
    fun onMediaOpened() {
        navigationRevision++
    }

    /** Preserves the shared state binding while recording each explicit settings transition. */
    private fun settingsVisibility(initial: Boolean): MutableState<Boolean> =
        object : MutableState<Boolean> {
            private val visible = mutableStateOf(initial)

            override var value: Boolean
                get() = visible.value
                set(value) {
                    if (visible.value == value) return
                    navigationRevision++
                    visible.value = value
                }

            override fun component1(): Boolean = value

            override fun component2(): (Boolean) -> Unit = { value = it }
        }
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
            )
        },
        restore = { saved ->
            val savedAccountRef = (saved[1] as String).takeIf { saved[0] as Boolean }
            val savedChatId = (saved[3] as String).takeIf { saved[2] as Boolean }
            val identityMatches =
                savedAccountRef == accountRef &&
                    savedChatId == chatId &&
                    saved[4] == runtimeGeneration
            ConversationSurfaceState(
                showDetailsInitially = identityMatches && saved[5] as Boolean,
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
            )
        },
    )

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
