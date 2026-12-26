package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
 * identifier (npub / NIP-05) — issue #344. An npub resolves on the device. A
 * NIP-05 address names a domain to contact, so it waits at [LookupOffered] for
 * a tap (#6093), then passes through [Resolving] before landing on [Resolved]
 * or [Failed]. [None] is the ordinary plain-text-query case where the chat list
 * filters as before.
 */
internal sealed interface IdentifierResolution {
    data object None : IdentifierResolution

    /** Nothing has been sent to [domain]; a tap may look the typed address up there. */
    data class LookupOffered(
        val domain: String,
    ) : IdentifierResolution

    data object Resolving : IdentifierResolution

    /** Holds the decoded account ID for profile lookups and the npub for opening or copying. */
    data class Resolved(
        val npub: String,
        val accountIdHex: String,
    ) : IdentifierResolution

    /** Resolution failed; [messageRes] is the inline error to show. [canRetry] offers another lookup by tap. */
    data class Failed(
        @StringRes val messageRes: Int,
        val arg: String? = null,
        val canRetry: Boolean = false,
    ) : IdentifierResolution
}

/**
 * The resolution of one search text for one account and runtime. A tap is counted here, so permission to
 * contact a domain, and any late answer, is forgotten together with the text it was given for.
 */
@Stable
internal class ChatListIdentifierLookup(
    val identifier: ChatListIdentifierSearch.Identifier?,
) {
    var resolution by mutableStateOf(
        when (identifier) {
            is ChatListIdentifierSearch.Identifier.Nip05 -> IdentifierResolution.LookupOffered(identifier.domain)
            is ChatListIdentifierSearch.Identifier.Npub, null -> IdentifierResolution.None
        },
    )
        internal set

    /** How many times the person asked to contact the domain. Zero means nothing may be sent. */
    var requests by mutableIntStateOf(0)
        private set

    /** Asks for one lookup of this exact address. A second tap while it runs asks for nothing more. */
    fun lookUp() {
        if (identifier !is ChatListIdentifierSearch.Identifier.Nip05) return
        if (resolution == IdentifierResolution.Resolving) return
        resolution = IdentifierResolution.Resolving
        requests++
    }
}

/**
 * Validates pasted npubs locally and contacts a typed address's domain only after
 * [ChatListIdentifierLookup.lookUp]. Any change of text, account or runtime, and sign-out, cancels the lookup.
 */
@Composable
internal fun rememberChatListIdentifierResolution(
    trimmedQuery: String,
    appState: WhiteNoiseAppState,
    browsingAttachments: Boolean,
    resolveAddress: suspend (String) -> String? = { Nip05Resolver.resolve(it) },
): ChatListIdentifierLookup {
    val closing = appState.signOutInProgress || appState.wipeInProgress
    val lookup =
        remember(trimmedQuery, browsingAttachments, appState.activeAccountRef, appState.runtimeGeneration, closing) {
            val allowBareDomain = !browsingAttachments
            ChatListIdentifierLookup(
                ChatListIdentifierSearch.classify(trimmedQuery, allowBareDomain).takeUnless { closing },
            )
        }
    LaunchedEffect(lookup, lookup.requests) {
        when (val id = lookup.identifier) {
            null -> Unit
            is ChatListIdentifierSearch.Identifier.Npub -> {
                // accountIdHex validates the bech32 key (rejecting a checksum
                // failure that the cheap format check in ProfileLink lets
                // through); a non-null result means the npub is real.
                val hex = appState.accountIdHex(id.npub)
                lookup.resolution =
                    if (hex != null) {
                        IdentifierResolution.Resolved(id.npub, hex)
                    } else {
                        IdentifierResolution.Failed(R.string.chat_list_search_invalid_npub)
                    }
            }
            is ChatListIdentifierSearch.Identifier.Nip05 ->
                if (lookup.requests > 0) {
                    lookup.resolution = lookUpAddress(id.identifier, appState, resolveAddress)
                }
        }
    }
    return lookup
}

/** Contacts the domain of [address] once and reports a person to open or a failure that can be retried. */
private suspend fun lookUpAddress(
    address: String,
    appState: WhiteNoiseAppState,
    resolveAddress: suspend (String) -> String?,
): IdentifierResolution {
    val hex = resolveAddress(address)
    val npub =
        hex
            ?.let { appState.resolveNpubForDisplay(it) }
            ?.takeIf { it.startsWith("npub1") }
    return if (npub != null && hex != null) {
        IdentifierResolution.Resolved(npub, hex)
    } else {
        IdentifierResolution.Failed(R.string.chat_list_search_nip05_not_found, address, canRetry = true)
    }
}

/** A transient local lookup outcome, never shared across request ownership. */
internal data class GlobalSearchLookupResult<T>(
    val request: Any,
    val value: T? = null,
    val error: ErrorPresentation? = null,
)

/**
 * Complete loading on failure, but never publish work cancelled by a newer query or account. [pauseMillis] is asked
 * once for each request, also a disabled one, how long its lookup waits.
 */
@Composable
internal fun <T> rememberGlobalSearchLookup(
    request: Any,
    enabled: Boolean,
    operationCode: String,
    pauseMillis: () -> Long = { 0L },
    lookup: suspend () -> T,
): GlobalSearchLookupResult<T>? {
    var result by remember(request, enabled) { mutableStateOf<GlobalSearchLookupResult<T>?>(null) }
    LaunchedEffect(request, enabled) {
        val wait = pauseMillis()
        if (!enabled) return@LaunchedEffect
        delay(wait)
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
