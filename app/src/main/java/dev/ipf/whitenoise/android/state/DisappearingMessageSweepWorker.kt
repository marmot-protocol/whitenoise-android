package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.Operation
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.concurrent.TimeUnit

/** Test seam for the existing account sweep. */
internal typealias PerformDisappearingMessageSweep = suspend (WhiteNoiseApplication) -> Unit

/** Background account work (expiry sweeps, history backups) runs only for a locally signed-in signing identity. */
internal fun hasSignedInAccount(rows: List<AccountSummaryFfi>): Boolean = rows.any { it.isSignedInSigningAccount() }

/**
 * Periodic background sweep for expired messages in closed conversations (#745).
 * Checks MDK's account inventory before starting notification or relay work, then delegates
 * eligible accounts to [WhiteNoiseAppState.sweepExpiredDisappearingMessages].
 */
class DisappearingMessageSweepWorker : CoroutineWorker {
    private val sweepOverride: PerformDisappearingMessageSweep?
    private val runtimeOverride: BackgroundAccountWorkerRuntime?

    constructor(
        appContext: Context,
        params: WorkerParameters,
    ) : this(appContext, params, null, null)

    internal constructor(
        appContext: Context,
        params: WorkerParameters,
        sweepOverride: PerformDisappearingMessageSweep?,
        runtimeOverride: BackgroundAccountWorkerRuntime? = null,
    ) : super(appContext, params) {
        this.sweepOverride = sweepOverride
        this.runtimeOverride = runtimeOverride
    }

    /** Skips ineligible inventories, retries uncertain reads or sweep failures, and preserves cancellation. */
    override suspend fun doWork(): Result =
        runBackgroundAccountWorker(
            applicationContext = applicationContext,
            runtimeOverride = runtimeOverride,
            onFailure = { error -> if (BuildConfig.DEBUG) Log.w(TAG, "background sweep failed", error) },
        ) { app ->
            val override = sweepOverride
            if (override == null) app.appState.sweepExpiredDisappearingMessages() else override(app)
            true
        }

    companion object {
        private const val TAG = "DMSweepWorker"
        private const val UNIQUE_WORK_NAME = "disappearing_message_sweep"
        private const val SWEEP_INTERVAL_HOURS = 1L

        /** Keeps persisted work in sync with the account list; a null list leaves the current schedule alone. */
        internal suspend fun observeAccountInventory(
            context: Context,
            authoritativeAccounts: Flow<List<AccountSummaryFfi>?>,
        ) = observePeriodicWorkEligibility(
            eligibility = authoritativeAccounts.map { accounts -> accounts?.let(::hasSignedInAccount) },
            logTag = TAG,
            retryMessage = "retention sweep scheduling will retry",
            reconcile = { eligible -> reconcileSchedule(context, eligible) },
        )

        /** Reconciles a definitive signing-account snapshot without resetting an active job's cadence. */
        internal fun reconcileSchedule(
            context: Context,
            hasEligibleAccount: Boolean,
        ): Operation =
            reconcilePeriodicWork(
                context = context,
                uniqueWorkName = UNIQUE_WORK_NAME,
                eligible = hasEligibleAccount,
                policy = ExistingPeriodicWorkPolicy.UPDATE,
            ) {
                // Keep expiry sweeps free of battery constraints so required expiry is never deferred indefinitely.
                PeriodicWorkRequestBuilder<DisappearingMessageSweepWorker>(SWEEP_INTERVAL_HOURS, TimeUnit.HOURS).build()
            }
    }
}
