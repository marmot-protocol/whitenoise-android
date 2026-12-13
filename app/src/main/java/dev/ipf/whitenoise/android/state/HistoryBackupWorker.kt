package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.Operation
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.util.concurrent.TimeUnit

/**
 * Gives MDK's account history backups a regular chance to run while the device is charging on an unmetered network
 * (#3655). Scheduled with the app's other periodic work; like the expiry sweep, a visit checks MDK's account inventory
 * before starting the runtime, and MDK answers NotStarted for accounts with backups off. Stopping the work
 * (constraints lost, runtime closed) detaches the wait; MDK settles any pass it already admitted.
 */
class HistoryBackupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    /** Runs due backup passes for eligible accounts and retries an unsettled visit. */
    override suspend fun doWork(): Result =
        runBackgroundAccountWorker(
            applicationContext = applicationContext,
            onFailure = { Log.w(TAG, "backup_visit_failed ${it.javaClass.simpleName}") },
        ) { app ->
            app.appState.runDueHistoryBackups(PASS_BUDGET_MILLIS)
        }

    companion object {
        private const val TAG = "HistoryBackupWorker"
        private const val UNIQUE_WORK_NAME = "history_backup"

        /** MDK writes at most daily; a twice-daily visit catches a due pass soon after it becomes due. */
        private const val VISIT_INTERVAL_HOURS = 12L

        /** Stays under WorkManager's ten-minute execution limit. */
        private const val PASS_BUDGET_MILLIS = 8L * 60L * 1000L

        /** Limits visits to charging devices on unmetered networks with sufficient battery. */
        internal fun constraints(): Constraints =
            Constraints
                .Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresCharging(true)
                .setRequiresBatteryNotLow(true)
                .build()

        /**
         * Cancels persisted backup work as soon as the last signing account is gone. Keep the previous schedule
         * when the inventory is unknown, and defer new work until the first-frame scheduling handoff.
         */
        internal suspend fun observeAccountInventory(
            context: Context,
            authoritativeAccounts: Flow<List<AccountSummaryFfi>?>,
            schedulingReleased: Flow<Boolean>,
        ) = observePeriodicWorkEligibility(
            eligibility =
                combine(authoritativeAccounts, schedulingReleased) { accounts, released ->
                    accounts?.let(::hasSignedInAccount)?.takeIf { eligible -> !eligible || released }
                },
            logTag = TAG,
            retryMessage = "backup scheduling will retry",
            reconcile = { eligible -> reconcileSchedule(context, eligible) },
        )

        /** Keeps the cadence for an eligible inventory or cancels the unique job when signed out. */
        internal fun reconcileSchedule(
            context: Context,
            eligible: Boolean,
        ): Operation =
            reconcilePeriodicWork(
                context = context,
                uniqueWorkName = UNIQUE_WORK_NAME,
                eligible = eligible,
                policy = ExistingPeriodicWorkPolicy.KEEP,
            ) {
                PeriodicWorkRequestBuilder<HistoryBackupWorker>(VISIT_INTERVAL_HOURS, TimeUnit.HOURS)
                    .setConstraints(constraints())
                    .build()
            }
    }
}
