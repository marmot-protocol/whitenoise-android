package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Deferred profile-avatar prewarm eligibility captured at queue time and rechecked when the URL lands. */
internal class PendingAvatarPreWarm(
    val accountRef: String?,
    val isEligible: () -> Boolean,
)

/** App-state inputs the profile presentation cache reads at call time. */
internal interface AppProfilePresentationHost {
    val accounts: List<AccountSummaryFfi>
    val activeAccountRef: String?
    val profileScope: CoroutineScope
    val profileCacheLifetime: StalenessGuard

    fun marmot(): MarmotInterface

    /** Whether a live native runtime is currently attached to the host. */
    fun hasMarmotRuntime(): Boolean = true

    suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T

    suspend fun <T> marmotIo(
        traceSection: String,
        block: suspend MarmotInterface.() -> T,
    ): T

    fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt

    /** Whether speculative remote avatar prewarming for [accountIdHex] under [accountRef] is disallowed. */
    fun isProfileAvatarPreWarmBlocked(
        accountRef: String?,
        accountIdHex: String,
    ): Boolean = false

    /** Authoritative off-main check for device and App Lock remote avatar fetch admission. */
    fun isRemoteAvatarFetchAllowed(): Boolean = true

    /** A changed presentation refreshes notification identities and private contact overrides. */
    fun onProfilePresentationChanged(
        accountIdHex: String,
        presentation: ProfilePresentation,
    )
}

/** Wires [AppProfilePresentations] against [WhiteNoiseAppState]'s live caches, mirrors, and refresh hooks. */
internal fun WhiteNoiseAppState.newAppProfilePresentationHost(): AppProfilePresentationHost {
    val state = this
    return object : AppProfilePresentationHost {
        override val accounts: List<AccountSummaryFfi> get() = state.accounts
        override val activeAccountRef: String? get() = state.activeAccountRef
        override val profileScope: CoroutineScope get() = state.profileScope
        override val profileCacheLifetime: StalenessGuard get() = state.profileCacheLifetime

        override fun marmot(): MarmotInterface = state.marmot()

        /** True when [state] currently owns an initialized native runtime. */
        override fun hasMarmotRuntime(): Boolean = state.marmotOrNull() != null

        override suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T = state.marmotIo(block)

        override suspend fun <T> marmotIo(
            traceSection: String,
            block: suspend MarmotInterface.() -> T,
        ): T = state.marmotIo(traceSection, block)

        override fun beginHostPerformance(op: HostPerformanceOperationFfi) = state.beginHostPerformance(op)

        override fun isProfileAvatarPreWarmBlocked(
            accountRef: String?,
            accountIdHex: String,
        ): Boolean =
            !state.appLock.notificationActionsAllowed ||
                runtimeMirrors.blocks.isBlockedOrUnresolved(accountRef, accountIdHex)

        override fun isRemoteAvatarFetchAllowed(): Boolean = state.notificationRemoteAvatarFetchAllowed()

        override fun onProfilePresentationChanged(
            accountIdHex: String,
            presentation: ProfilePresentation,
        ) {
            scheduleInviteNotificationIdentityRefresh(accountIdHex, presentation)
            refreshProfileNotificationChannelLabels(accountIdHex, presentation.displayName)
            val viewers =
                accounts.filter { !it.signedOut && contactPictureStore.hasChoice(it.label, accountIdHex) }
            viewers.forEach { account ->
                mutationsScope.launch {
                    contactDetails.refreshPrivateContactPresentation(account.label, accountIdHex)
                }
            }
        }
    }
}

/**
 * Starts profile-avatar pre-warming for [accountIdHex] in [domain], rechecking [isEligible] before any
 * immediate or deferred remote fetch so blocked senders and unaccepted invites never fetch remotely.
 */
internal fun WhiteNoiseAppState.preWarmProfileAvatar(
    accountIdHex: String,
    domain: MediaTrustDomain = AvatarImageLoader.publicProfiles(),
    isEligible: () -> Boolean = { true },
) = profiles.preWarmProfileAvatar(accountIdHex, domain, isEligible)

/** Queues a profile-avatar pre-warm with both synchronous eligibility and off-main lock admission. */
internal fun AppProfilePresentationHost.queueProfileAvatarPreWarm(
    url: String?,
    domain: MediaTrustDomain,
    accountIdHex: String,
    allowPreWarm: () -> Boolean,
) = AvatarImageLoader.preWarm(
    url = url,
    domain = domain,
    owner = accountIdHex,
    allowPreWarm = allowPreWarm,
    allowRemoteFetch = ::isRemoteAvatarFetchAllowed,
)
