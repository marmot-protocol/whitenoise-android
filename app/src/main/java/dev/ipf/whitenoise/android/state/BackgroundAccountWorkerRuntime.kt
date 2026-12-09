package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.MarmotClientRootGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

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
    ): T {
        var borrowed: Offer? = null
        try {
            val eligible =
                withContext(Dispatchers.IO) {
                    MarmotClientRootGate.withLease {
                        val live = existingRuntime()
                        if (live != null) {
                            hasSignedInAccount(live.listAccounts())
                        } else {
                            borrowed = offered ?: openIfEligible()?.also { offered = it }
                            borrowed?.let { it.visits += 1 }
                            borrowed != null
                        }
                    }
                }
            return if (eligible) work() else skipped
        } finally {
            // Cancellation at the return from IO can suppress the eligibility result, but the borrowed offer is owned.
            borrowed?.let { offer ->
                withContext(NonCancellable) { release(offer) }
            }
        }
    }

    /** Closes an empty or unreadable client's lease before any other caller can open the root. */
    private suspend fun openIfEligible(): Offer? {
        val runtime = openRuntime()
        var eligible = false
        try {
            eligible = hasSignedInAccount(runtime.marmot.listAccounts())
            return if (eligible) Offer(runtime) else null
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
