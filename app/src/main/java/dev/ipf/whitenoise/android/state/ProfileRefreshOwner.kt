package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.MarmotClient

/** The account a profile refresh was requested for, and the account-cache lifetime it was requested in. */
internal data class ProfileRefreshOwner(
    val accountRef: String?,
    val epoch: Long,
)

/** The owner of a refresh requested now. */
internal fun AppProfilePresentations.refreshOwner() = refreshOwner(profileCacheLifetime.capture())

/** The owner of a refresh requested now for the account-cache lifetime [epoch]. */
internal fun AppProfilePresentations.refreshOwner(epoch: Long) = ProfileRefreshOwner(activeAccountRef, epoch)

/** Whether no other account became active and no account data was cleared since [owner] requested a refresh. */
internal fun AppProfilePresentations.isCurrentRefresh(owner: ProfileRefreshOwner): Boolean =
    profileCacheLifetime.isCurrent(owner.epoch) &&
        (owner.accountRef == null || owner.accountRef == activeAccountRef)

/**
 * Asks the bootstrap relays and [owner]'s own for [accountIdHex]'s profile, and returns whether it did. A refresh that
 * [isCurrent] calls stale asks nothing, so it tells no relay of the next account whom the previous one knows.
 */
internal suspend fun MarmotInterface.refreshProfileFor(
    owner: ProfileRefreshOwner,
    accountIdHex: String,
    isCurrent: () -> Boolean,
): Boolean {
    if (!isCurrent()) return false
    val accountRelays =
        owner.accountRef
            ?.let { runCatchingCancellable { accountNip65Relays(it) }.getOrNull() }
            .orEmpty()
    val relays = profileLookupRelays(MarmotClient.bootstrapRelays, accountRelays)
    if (!isCurrent()) return false
    refreshProfile(accountIdHex, relays)
    return true
}
