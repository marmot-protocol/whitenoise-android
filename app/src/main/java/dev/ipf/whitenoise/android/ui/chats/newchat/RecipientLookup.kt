package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.ChatListIdentifierSearch
import dev.ipf.whitenoise.android.core.withLocalRecipientDisplayNames
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * The external lookups a person asked for, held for one exact query, account and runtime. An edit replaces
 * the whole object, so an earlier tap, or a callback captured before the edit, cannot authorize other text.
 */
@Stable
internal class RecipientLookupConsent {
    private var issued = 0

    /** Zero until the person asks for the directory; every tap, including Retry, gets a new number. */
    var directoryAttempt by mutableIntStateOf(0)
        private set

    /** Zero until the person asks the address's own domain. */
    var addressAttempt by mutableIntStateOf(0)
        private set

    /** Counts retries of the on-device search, which needs no permission. */
    var deviceAttempt by mutableIntStateOf(0)
        private set

    /** Allows one directory search of this exact query. */
    fun searchDirectory() {
        directoryAttempt = ++issued
    }

    /** Allows one request to the domain of this exact address. */
    fun lookUpAddress() {
        addressAttempt = ++issued
    }

    /** Repeats the on-device search after it failed. */
    fun retryDevice() {
        deviceAttempt++
    }

    /** Withdraws only the lookup [progress] describes, so finished results of the other one stay. */
    fun cancel(progress: RecipientLookupProgress) {
        when (progress) {
            RecipientLookupProgress.Directory -> directoryAttempt = 0
            is RecipientLookupProgress.Address -> addressAttempt = 0
        }
    }
}

/** The external service a lookup is waiting for. */
internal sealed interface RecipientLookupProgress {
    data object Directory : RecipientLookupProgress

    data class Address(
        val domain: String,
    ) : RecipientLookupProgress
}

/** How far a search that listed nobody has looked. */
internal enum class RecipientSearchReach { Device, Everywhere }

/** What a recipient picker shows below its matches. */
internal data class RecipientLookupFeedback(
    val progress: RecipientLookupProgress? = null,
    val offersDirectory: Boolean = false,
    /** The domain a complete address can be looked up on, or null when there is nothing to offer. */
    val offeredDomain: String? = null,
    val addressFailed: Boolean = false,
    val directoryFailed: Boolean = false,
    val directoryIncomplete: Boolean = false,
    val deviceFailed: Boolean = false,
    /** Set once a search finished without a failure, for a picker that lists nobody. */
    val finished: RecipientSearchReach? = null,
) {
    val hasFailure get() = addressFailed || directoryFailed || directoryIncomplete || deviceFailed

    /** True once nothing is running and the person has a result, a failure or an offer to act on. */
    val isIdle get() = progress == null && (finished != null || hasFailure)
}

/** The lookup actions of a recipient picker. Only the first two send anything outside the device. */
internal data class RecipientLookupActions(
    val searchDirectory: () -> Unit,
    val lookUpAddress: () -> Unit,
    val cancel: (RecipientLookupProgress) -> Unit,
    val retryDevice: () -> Unit,
) {
    /** The same actions, ignored unless [allowed] still holds when they are tapped. */
    fun guardedBy(allowed: () -> Boolean) =
        RecipientLookupActions(
            searchDirectory = { if (allowed()) searchDirectory() },
            lookUpAddress = { if (allowed()) lookUpAddress() },
            cancel = { if (allowed()) cancel(it) },
            retryDevice = { if (allowed()) retryDevice() },
        )
}

/** One recipient field's matches, resolved identity and lookup actions. */
internal data class RecipientLookup(
    val resolution: RecipientResolution,
    val search: RecipientUserSearchState,
    val feedback: RecipientLookupFeedback,
    val actions: RecipientLookupActions,
)

/**
 * Searches this device for [query] while the person types, and the public directory or the address's domain
 * only after they ask. New message, New group, Add members and Share user all search through here.
 */
@Composable
internal fun rememberRecipientLookup(
    query: String,
    appState: WhiteNoiseAppState,
    onStage: (RecipientResolutionStage) -> Unit = {},
): RecipientLookup {
    val trimmed = query.trim()
    val source = rememberRecipientSearchSource(appState)
    val accountRef = appState.activeAccountRef
    val accountIdHex = appState.activeAccount?.accountIdHex
    val runtimeGeneration = appState.runtimeGeneration
    val available = accountRef != null && !appState.signOutInProgress && !appState.wipeInProgress
    // Keyed on the text as typed, so an edit that only adds or removes a space also stops a running lookup.
    val consent =
        remember(query, accountRef, accountIdHex, runtimeGeneration, available) { RecipientLookupConsent() }
    val resolution = rememberRecipientResolution(trimmed, appState, consent.addressAttempt, onStage)
    val searchable = trimmed.takeIf { resolution.resolvedHex == null }.orEmpty()
    val usesDirectory = available && usesRecipientDirectorySearch(searchable, appState::accountIdHexForMention)
    val device by rememberRecipientUserSearchState(searchable, appState, consent.deviceAttempt)
    val request =
        accountIdHex?.takeIf { usesDirectory && consent.directoryAttempt > 0 }?.let {
            RecipientDirectorySearch(searchable, accountRef, it, runtimeGeneration, consent.directoryAttempt)
        }
    val directory = rememberRecipientDirectorySearchState(request, source)
    // Taken at the first tap and kept through Retry, so nobody found by the lookup moves above a known person.
    val asked = consent.directoryAttempt > 0
    val listedBefore =
        remember(consent, asked) {
            if (asked) device.candidates.mapTo(HashSet()) { it.accountIdHex } else null
        }
    val names = appState.profileRevisionForCompose
    val followsUnchanged = remember(request) { appState.relationshipRevision } == appState.relationshipRevision
    val candidates =
        remember(device.candidates, directory.candidates, followsUnchanged, listedBefore, accountRef, names) {
            val rows = withDirectoryResults(device.candidates, directory.candidates, followsUnchanged, listedBefore)
            withLocalRecipientDisplayNames(rows) { appState.contactNicknameFor(accountRef, it) }
        }
    return RecipientLookup(
        resolution = resolution,
        search = device.copy(candidates = candidates),
        feedback = recipientLookupFeedback(trimmed, usesDirectory, consent, resolution, device, directory),
        actions =
            remember(consent) {
                RecipientLookupActions(
                    consent::searchDirectory,
                    consent::lookUpAddress,
                    consent::cancel,
                    consent::retryDevice,
                )
            },
    )
}

/** Projects the current searches into what the picker offers, reports and can retry. */
@Suppress("LongParameterList") // Each input is one independent search signal.
internal fun recipientLookupFeedback(
    query: String,
    usesDirectory: Boolean,
    consent: RecipientLookupConsent,
    resolution: RecipientResolution,
    device: RecipientUserSearchState,
    directory: RecipientUserSearchState,
): RecipientLookupFeedback {
    if (query.isBlank()) return RecipientLookupFeedback()
    val domain = recipientAddressDomain(query)
    val resolving = resolution.state == RecipientPreviewState.Resolving
    val progress =
        when {
            domain != null && resolving -> RecipientLookupProgress.Address(domain)
            directory.isSearching -> RecipientLookupProgress.Directory
            else -> null
        }
    // Offers wait for the on-device search, so a tap never lands on a row that late matches just moved.
    if (progress != null || resolving || device.isSearching) return RecipientLookupFeedback(progress)
    val settled =
        RecipientLookupFeedback(
            offersDirectory = usesDirectory && consent.directoryAttempt == 0,
            offeredDomain = domain?.takeIf { usesDirectory && consent.addressAttempt == 0 },
            addressFailed = consent.addressAttempt > 0 && recipientAddressLookupFailed(query, resolution.state),
            directoryFailed = directory.failed,
            directoryIncomplete = directory.isIncomplete && !directory.failed,
            deviceFailed = device.failed,
        )
    val reach = if (settled.offersDirectory) RecipientSearchReach.Device else RecipientSearchReach.Everywhere
    return settled.copy(finished = reach.takeUnless { settled.hasFailure })
}

/** The domain a complete NIP-05 address or bare domain is looked up on, or null for any other query. */
internal fun recipientAddressDomain(query: String): String? =
    (ChatListIdentifierSearch.classify(query) as? ChatListIdentifierSearch.Identifier.Nip05)
        ?.identifier
        ?.substringAfterLast('@')

/** Directory success cannot hide a failed HTTPS identity lookup in any recipient picker. */
internal fun recipientAddressLookupFailed(
    query: String,
    state: RecipientPreviewState,
): Boolean = state == RecipientPreviewState.Invalid && recipientAddressDomain(query) != null
