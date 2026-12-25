package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.whitenoise.android.R

/** What reading the published relay lists found for the lists an edit is about to replace (#3818). */
internal sealed interface UnseenRelayListRead {
    /** Every list is cached on this device, or the read found it, so an edit starts from the published relays. */
    data object Known : UnseenRelayListRead

    /** The read finished without finding [kinds]. An edit would start new lists and could replace unseen ones. */
    data class NotFound(
        val kinds: Set<RelayListKind>,
    ) : UnseenRelayListRead

    /** The cache or the read failed, so nothing may be published. */
    data object Failed : UnseenRelayListRead
}

/**
 * Before the first edit of a [kinds] list that the cache reports as missing, reads the account's published lists, so
 * an edit never replaces a list this device has not seen (#3818). MarmotKit merges a list the read finds into its
 * cache, and the edit starts from there. A failed read says that nothing was published, while [account] is still the
 * one on screen. A cache that cannot be read fails the same way, because it may hide a missing list that the edit's
 * own read of the cache would then miss.
 */
internal suspend fun WhiteNoiseAppState.readUnseenRelayLists(
    account: String,
    kinds: Set<RelayListKind>,
): UnseenRelayListRead {
    if (kinds.isEmpty()) return UnseenRelayListRead.Known
    val guard = RelayPublicationGuard(this, account)
    val unseen =
        loadAccountRelayLists(account)?.missing?.let { cached ->
            kinds.filterTo(mutableSetOf()) { it.missingKind in cached }
        }
    if (unseen?.isEmpty() == true) return UnseenRelayListRead.Known
    val notFound =
        unseen?.let { toRead ->
            refreshAccountRelayLists(account)?.let { lists ->
                toRead.filterTo(mutableSetOf()) { it.missingKind in lists.missing }
            }
        }
    return when {
        notFound == null -> {
            guard.runIfCurrent { present(R.string.toast_relay_update_failed, R.string.relay_list_read_failed_kept) }
            UnseenRelayListRead.Failed
        }
        notFound.isEmpty() -> UnseenRelayListRead.Known
        else -> UnseenRelayListRead.NotFound(notFound)
    }
}

/**
 * Reads the [kind] list before an edit that did not confirm a new one, and says why nothing may be published when the
 * edit must stop. A failed read has already said so, and a read that finds no list says to start one with Add relay,
 * the only place that asks first.
 */
internal suspend fun WhiteNoiseAppState.mayEditUnseenRelayList(
    account: String,
    kind: RelayListKind,
): Boolean {
    val guard = RelayPublicationGuard(this, account)
    return when (readUnseenRelayLists(account, setOf(kind))) {
        UnseenRelayListRead.Known -> true
        UnseenRelayListRead.Failed -> false
        is UnseenRelayListRead.NotFound -> {
            guard.runIfCurrent { present(R.string.toast_relay_update_failed, R.string.relay_list_not_found_kept) }
            false
        }
    }
}

/** How MarmotKit names this list when it reports it missing. */
private val RelayListKind.missingKind: MissingRelayListKindFfi
    get() =
        when (this) {
            RelayListKind.Nip65 -> MissingRelayListKindFfi.NIP65
            RelayListKind.Inbox -> MissingRelayListKindFfi.INBOX
        }
