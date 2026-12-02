package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatListIdentifierSearch
import dev.ipf.whitenoise.android.core.Nip05Resolver
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.delay

/**
 * Resolution state for a chat-list search query that parsed as a Nostr
 * identifier (npub / NIP-05) — issue #344. An npub resolves synchronously to
 * its key; a NIP-05 address has to be looked up over the network, so it passes
 * through [Resolving] before landing on [Resolved] or [Failed]. [None] is the
 * ordinary plain-text-query case where the chat list filters as before.
 */
internal sealed interface IdentifierResolution {
    data object None : IdentifierResolution

    data object Resolving : IdentifierResolution

    /** Holds the decoded account ID for profile lookups and the npub for opening or copying. */
    data class Resolved(
        val npub: String,
        val accountIdHex: String,
    ) : IdentifierResolution

    /** Resolution failed; [messageRes] is the inline error to show. */
    data class Failed(
        @StringRes val messageRes: Int,
        val arg: String? = null,
    ) : IdentifierResolution
}

/** Validates pasted npubs locally and cancels debounced NIP-05 lookups when the search query changes. */
@Composable
internal fun rememberChatListIdentifierResolution(
    trimmedQuery: String,
    appState: WhiteNoiseAppState,
): State<IdentifierResolution> {
    val resolution = remember { mutableStateOf<IdentifierResolution>(IdentifierResolution.None) }
    LaunchedEffect(trimmedQuery) {
        when (val id = ChatListIdentifierSearch.classify(trimmedQuery)) {
            null -> resolution.value = IdentifierResolution.None
            is ChatListIdentifierSearch.Identifier.Npub -> {
                // accountIdHex validates the bech32 key (rejecting a checksum
                // failure that the cheap format check in ProfileLink lets
                // through); a non-null result means the npub is real.
                val hex = appState.accountIdHex(id.npub)
                resolution.value =
                    if (hex != null) {
                        IdentifierResolution.Resolved(id.npub, hex)
                    } else {
                        IdentifierResolution.Failed(R.string.chat_list_search_invalid_npub)
                    }
            }
            is ChatListIdentifierSearch.Identifier.Nip05 -> {
                resolution.value = IdentifierResolution.Resolving
                // Small debounce so a half-typed address (e.g. mid-domain)
                // doesn't fire a lookup on every keystroke; the effect re-keys
                // and cancels the prior attempt as the user keeps typing.
                delay(CHAT_LIST_SEARCH_DEBOUNCE_MS)
                val hex = Nip05Resolver.resolve(id.identifier)
                val npub = presentableIdentifierNpub(hex, appState::npubForDisplay)
                resolution.value =
                    if (npub != null && hex != null) {
                        IdentifierResolution.Resolved(npub, hex)
                    } else {
                        IdentifierResolution.Failed(
                            R.string.chat_list_search_nip05_not_found,
                            id.identifier,
                        )
                    }
            }
        }
    }
    return resolution
}
