package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.MarmotClientRootGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Authoritative client and account inventory captured for one background worker visit. */
internal data class BackgroundAccountVisit(
    val marmot: MarmotInterface,
    val accounts: List<AccountSummaryFfi>,
)

/** Selects the production bootstrap client under the same root lease used to publish it. */
internal fun openBootstrapMarmotRuntime(context: Context): AppMarmotRuntime {
    val app = context.applicationContext as? WhiteNoiseApplication
    return app?.backgroundAccountWorkerRuntime?.takeForBootstrap() ?: openMarmotRuntime(context)
}

/** Shares an eligible cold preflight client with bootstrap while the requesting worker still owns its visit. */
internal class BackgroundAccountWorkerRuntime(
    private val existingRuntime: () -> MarmotInterface?,
    private val openRuntime: () -> AppMarmotRuntime,
) {
    private class Offer(
        val runtime: AppMarmotRuntime,
        var visits: Int = 0,
    )

    private var offered: Offer? = null

    /** Transfers the only outstanding cold client to bootstrap under the native root lease. */
    fun takeForBootstrap(): AppMarmotRuntime? = offered?.runtime.also { offered = null }

    /**
     * Runs [work] only after an authoritative signed-in account read. An ineligible read leaves app state cold.
     * Bootstrap can adopt the unstarted client. If it never does, the last visit closes it even on cancellation.
     */
    suspend fun <T> visit(
        skipped: T,
        work: suspend () -> T,
    ): T = visitWithRuntime(skipped) { work() }

    /**
     * Runs [work] directly against either the live runtime or a borrowed cold client after verifying at least one
     * signed-in signing account exists. Leaves [WhiteNoiseAppState] uninitialized on cold visits and closes an
     * unadopted borrowed client once the last visit completes or cancels.
     */
    suspend fun <T> visitWithRuntime(
        skipped: T,
        work: suspend (BackgroundAccountVisit) -> T,
    ): T {
        var borrowed: Offer? = null
        try {
            val visit =
                withContext(Dispatchers.IO) {
                    MarmotClientRootGate.withLease {
                        acquireVisit()
                            ?.also { (_, offer) ->
                                borrowed = offer
                                offer?.let { it.visits += 1 }
                            }?.first
                    }
                }
            return if (visit != null) work(visit) else skipped
        } finally {
            // Cancellation at the return from IO can suppress the eligibility result, but the borrowed offer is owned.
            borrowed?.let { offer ->
                withContext(NonCancellable) { release(offer) }
            }
        }
    }

    /** Resolves an eligible live or borrowed visit under the native root lease without incrementing visit count yet. */
    private suspend fun acquireVisit(): Pair<BackgroundAccountVisit, Offer?>? {
        val live = existingRuntime()
        val existingOffer = if (live == null) offered else null
        return when {
            live != null -> {
                val accounts = live.listAccounts()
                if (hasSignedInAccount(accounts)) BackgroundAccountVisit(live, accounts) to null else null
            }
            existingOffer != null -> {
                val accounts = existingOffer.runtime.marmot.listAccounts()
                if (hasSignedInAccount(accounts)) {
                    BackgroundAccountVisit(existingOffer.runtime.marmot, accounts) to existingOffer
                } else {
                    null
                }
            }
            else ->
                openIfEligible()?.let { (offer, accounts) ->
                    offered = offer
                    BackgroundAccountVisit(offer.runtime.marmot, accounts) to offer
                }
        }
    }

    /** Closes an empty or unreadable client's lease before any other caller can open the root. */
    private suspend fun openIfEligible(): Pair<Offer, List<AccountSummaryFfi>>? {
        val runtime = openRuntime()
        var eligible = false
        try {
            val accounts = runtime.marmot.listAccounts()
            eligible = hasSignedInAccount(accounts)
            return if (eligible) Offer(runtime) to accounts else null
        } finally {
            if (!eligible) withContext(NonCancellable) { runtime.marmot.shutdownAndClose() }
        }
    }

    /** Releases only this visit's share of its offer. Bootstrap owns the client once it takes the offer. */
    private suspend fun release(offer: Offer) =
        withContext(Dispatchers.IO) {
            MarmotClientRootGate.withLease {
                offer.visits -= 1
                if (offered === offer && offer.visits == 0) {
                    offered = null
                    offer.runtime.marmot.shutdownAndClose()
                }
            }
        }
}
