package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.Operation
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withContext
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
    override suspend fun doWork(): Result {
        val app = applicationContext as? WhiteNoiseApplication ?: return Result.success()
        val settled =
            runCatchingCancellable {
                app.backgroundAccountWorkerRuntime.visit(skipped = true) {
                    withContext(Dispatchers.Main.immediate) { app.appState.runDueHistoryBackups(PASS_BUDGET_MILLIS) }
                }
            }.onFailure { Log.w(TAG, "backup_visit_failed ${it.javaClass.simpleName}") }.getOrDefault(false)
        return if (settled) Result.success() else Result.retry()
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
        ) {
            combine(authoritativeAccounts, schedulingReleased) { accounts, released ->
                accounts?.let(::hasSignedInAccount)?.takeIf { eligible -> !eligible || released }
            }.filterNotNull()
                .distinctUntilChanged()
                .onEach { eligible -> reconcileSchedule(context, eligible).await() }
                .retryWhen { error, _ ->
                    if (error !is Exception) return@retryWhen false
                    Log.w(TAG, "backup scheduling will retry")
                    delay(TimeUnit.MINUTES.toMillis(1))
                    true
                }.collect()
        }

        /** Keeps the cadence for an eligible inventory or cancels the unique job when signed out. */
        internal fun reconcileSchedule(
            context: Context,
            eligible: Boolean,
        ): Operation {
            val manager = WorkManager.getInstance(context.applicationContext)
            if (!eligible) return manager.cancelUniqueWork(UNIQUE_WORK_NAME)
            val request =
                PeriodicWorkRequestBuilder<HistoryBackupWorker>(VISIT_INTERVAL_HOURS, TimeUnit.HOURS)
                    .setConstraints(constraints())
                    .build()
            return manager.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
