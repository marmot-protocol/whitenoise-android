package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.Operation
import androidx.work.WorkManager
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Unique name under which releases before the feature's removal scheduled history backups. */
internal const val RETIRED_HISTORY_BACKUP_WORK_NAME = "history_backup"

/** Cancels periodic work an earlier version scheduled and this version no longer has a worker for (#6247). */
internal fun cancelRetiredPeriodicWork(context: Context): Operation =
    WorkManager.getInstance(context.applicationContext).cancelUniqueWork(RETIRED_HISTORY_BACKUP_WORK_NAME)

/**
 * Runs a background account worker visit through [runtimeOverride] or the app's background runtime
 * on the main-immediate dispatcher, retrying unsettled or failing non-cancellation visits.
 */
internal suspend fun runBackgroundAccountWorker(
    applicationContext: Context,
    runtimeOverride: BackgroundAccountWorkerRuntime? = null,
    onFailure: (Throwable) -> Unit,
    runVisit: suspend (WhiteNoiseApplication) -> Boolean,
): ListenableWorker.Result {
    val app = applicationContext as? WhiteNoiseApplication ?: return ListenableWorker.Result.success()
    val settled =
        runCatchingCancellable {
            val runtime = runtimeOverride ?: app.backgroundAccountWorkerRuntime
            runtime.visit(skipped = true) {
                withContext(Dispatchers.Main.immediate) { runVisit(app) }
            }
        }.onFailure(onFailure).getOrDefault(false)
    return if (settled) ListenableWorker.Result.success() else ListenableWorker.Result.retry()
}
