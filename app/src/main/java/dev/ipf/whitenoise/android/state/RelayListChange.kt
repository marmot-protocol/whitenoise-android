package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.RelayListPresenceFfi
import dev.ipf.marmotkit.RelayRoleFfi

/** Observed changes to a known published list, for display in Relay Settings. */
internal data class RelayListChange(
    val kind: RelayListKind,
    val added: Set<String>,
    val removed: Set<String>,
) {
    /** Carries forward earlier differences and cancels changes that were reversed before review. */
    fun withPending(
        previous: RelayListChange?,
        localEdit: RelayListChange? = null,
    ): RelayListChange? {
        val oldAdded = previous?.added.orEmpty()
        val oldRemoved = previous?.removed.orEmpty()
        val remainingAdded = oldAdded - removed
        val remainingRemoved = oldRemoved - added
        val netAdded = remainingAdded + (added - oldRemoved - localEdit?.added.orEmpty())
        val netRemoved = remainingRemoved + (removed - oldAdded - localEdit?.removed.orEmpty())
        if (netAdded.isEmpty() && netRemoved.isEmpty()) return null
        return RelayListChange(kind, netAdded, netRemoved)
    }
}

/** Compares known memberships, ignoring endpoint order and changes in a Profile relay's roles. */
internal fun relayListChanges(
    before: AccountRelayHealthFfi,
    after: AccountRelayHealthFfi,
): List<RelayListChange> =
    listOfNotNull(
        relayListChange(RelayListKind.Inbox, before.inboxMembership(), after.inboxMembership()),
        relayListChange(RelayListKind.Nip65, before.profileMembership(), after.profileMembership()),
    )

/** The typed presence distinguishes a published empty Inbox list from an undiscovered list. */
private fun AccountRelayHealthFfi.inboxMembership(): Set<String>? =
    if (inboxList == RelayListPresenceFfi.PUBLISHED) {
        rows.filter { RelayRoleFfi.INBOX in it.roles }.map { it.url }.toSet()
    } else {
        null
    }

/** The Profile projection has no presence marker, so an empty result is inconclusive. */
private fun AccountRelayHealthFfi.profileMembership(): Set<String>? =
    rows
        .filter { RelayRoleFfi.READ in it.roles || RelayRoleFfi.WRITE in it.roles }
        .map { it.url }
        .toSet()
        .takeIf { it.isNotEmpty() }

/** A first discovery or inconclusive result has no comparable baseline. */
internal fun relayListChange(
    kind: RelayListKind,
    before: Set<String>?,
    after: Set<String>?,
): RelayListChange? {
    if (before == null || after == null || before == after) return null
    val previous = before.mapTo(mutableSetOf()) { canonicalRelayForHealth(it) ?: it.trim() }
    val current = after.mapTo(mutableSetOf()) { canonicalRelayForHealth(it) ?: it.trim() }
    if (previous == current) return null
    return RelayListChange(kind, current - previous, previous - current)
}
