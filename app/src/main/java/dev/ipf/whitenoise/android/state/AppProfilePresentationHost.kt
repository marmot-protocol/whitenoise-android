package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CoroutineScope

/** App-state inputs the profile presentation cache reads at call time. */
internal interface AppProfilePresentationHost {
    val accounts: List<AccountSummaryFfi>
    val activeAccountRef: String?
    val profileScope: CoroutineScope
    val profileCacheLifetime: StalenessGuard

    fun marmot(): MarmotInterface

    suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T

    suspend fun <T> marmotIo(
        traceSection: String,
        block: suspend MarmotInterface.() -> T,
    ): T

    fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt

    /** A changed presentation refreshes notification identities and private contact overrides. */
    fun onProfilePresentationChanged(
        accountIdHex: String,
        presentation: ProfilePresentation,
    )
}
