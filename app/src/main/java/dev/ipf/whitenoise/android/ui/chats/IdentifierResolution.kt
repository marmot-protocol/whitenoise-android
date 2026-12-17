package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatListIdentifierSearch
import dev.ipf.whitenoise.android.core.Nip05Resolver
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.privacySafeErrorPresentation
import dev.ipf.whitenoise.android.state.resolveNpubForDisplay
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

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
    browsingAttachments: Boolean,
): State<IdentifierResolution> {
    val resolution = remember { mutableStateOf<IdentifierResolution>(IdentifierResolution.None) }
    LaunchedEffect(trimmedQuery, browsingAttachments) {
        when (val id = ChatListIdentifierSearch.classify(trimmedQuery, allowBareDomain = !browsingAttachments)) {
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
                val npub =
                    hex
                        ?.let { appState.resolveNpubForDisplay(it) }
                        ?.takeIf { it.startsWith("npub1") }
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

/** A transient local lookup outcome, never shared across request ownership. */
internal data class GlobalSearchLookupResult<T>(
    val request: Any,
    val value: T? = null,
    val error: ErrorPresentation? = null,
)

/** Complete loading on failure, but never publish work cancelled by a newer query or account. */
@Composable
internal fun <T> rememberGlobalSearchLookup(
    request: Any,
    enabled: Boolean,
    operationCode: String,
    debounceMillis: Long = CHAT_LIST_SEARCH_DEBOUNCE_MS,
    lookup: suspend () -> T,
): GlobalSearchLookupResult<T>? {
    var result by remember(request, enabled) { mutableStateOf<GlobalSearchLookupResult<T>?>(null) }
    LaunchedEffect(request, enabled) {
        if (!enabled) return@LaunchedEffect
        delay(debounceMillis)
        val completed =
            runCatchingCancellable { lookup() }.fold(
                onSuccess = { GlobalSearchLookupResult<T>(request, value = it) },
                onFailure = {
                    GlobalSearchLookupResult<T>(
                        request = request,
                        error = privacySafeErrorPresentation(operationCode, it),
                    )
                },
            )
        currentCoroutineContext().ensureActive()
        result = completed
    }
    return result?.takeIf { enabled && it.request === request }
}

internal fun presentableIdentifierNpub(
    resolvedAccountIdHex: String?,
    npubForDisplay: (String) -> String,
): String? =
    resolvedAccountIdHex
        ?.let(npubForDisplay)
        ?.takeIf { it.startsWith("npub1") }
