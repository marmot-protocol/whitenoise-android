package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.whitenoise.android.core.MarmotClient

/**
 * Where setup and refresh look for an account's existing lists. A restricted account must not ask the public indexers,
 * because MDK only drops indexers it adds itself and still contacts any relay the host names.
 */
internal fun discoveryRelaysFor(selectedRelaysOnly: Boolean): List<String> =
    if (selectedRelaysOnly) MarmotClient.bootstrapRelays else MarmotClient.discoveryRelays

/** MarmotKit refuses a relay fetch that names more endpoints than its per-route limit. */
private const val MAX_RELAYS_PER_REFRESH_FETCH = 16

/**
 * Looks for relay lists published by this account, including from other clients, leaving out the public indexers
 * when MDK keeps the account to its selected relays. MarmotKit merges each batch into
 * its cache and never clears a known list based on an empty or older answer. The last batch returns the merged status.
 * Returns null on failure so the caller can keep showing the last known status.
 */
internal suspend fun WhiteNoiseAppState.refreshAccountRelayLists(account: String): AccountRelayListsFfi? {
    val accountIdHex = accounts.firstOrNull { it.label == account }?.accountIdHex ?: return null
    return runCatchingCancellable {
        marmotIo {
            val cachedNip65 = runCatchingCancellable { accountRelayLists(account).nip65.relays }.getOrNull()
            // As MDK does, an unreadable choice counts as restricted.
            val restricted = runCatchingCancellable { accountSelectedRelaysOnly(account) }.getOrDefault(true)
            val candidates = discoveryRelaysFor(restricted) + cachedNip65.orEmpty()
            relayListRefreshBatches(classifyRelayEndpoints(candidates))
                .map { batch -> refreshUserRelayLists(accountIdHex, batch) }
                .lastOrNull()
        }
    }.getOrNull()
}

/**
 * Where a refresh looks for the account's lists: the discovery relays sign-in uses, then the cached NIP-65 relays the
 * account publishes to, in the order [classified] lists them. Each endpoint MarmotKit allows goes once, in its
 * spelling, in batches it accepts. One it would refuse is left out rather than failing the whole fetch, and the app's
 * publish checks do not apply to these reads.
 */
internal fun relayListRefreshBatches(classified: List<RelayEndpointClassificationFfi>): List<List<String>> =
    classified
        .filter { it.policy == RelayEndpointPolicyFfi.ALLOWED }
        .mapNotNull { it.normalizedEndpoint }
        .distinct()
        .chunked(MAX_RELAYS_PER_REFRESH_FETCH)
