package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.await
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.flow.first

/** Test seam for the existing account sweep. */
internal typealias PerformDisappearingMessageSweep = suspend (WhiteNoiseApplication) -> Unit

/** Background account work (expiry sweeps, history backups) runs only for a locally signed-in signing identity. */
internal fun hasSignedInAccount(rows: List<AccountSummaryFfi>): Boolean = rows.any { it.isSignedInSigningAccount() }

/**
 * One-shot background sweep for expired messages in closed conversations (#745).
 * A cold worker checks MDK's account inventory before starting notification or relay work,
 * then delegates eligible accounts to [WhiteNoiseAppState.sweepExpiredDisappearingMessages].
 * A separate deadline worker can be rescheduled without interrupting an admitted sweep.
 */
class DisappearingMessageSweepWorker : CoroutineWorker {
    private val sweepOverride: PerformDisappearingMessageSweep?
    private val runtimeOverride: BackgroundAccountWorkerRuntime?

    /** WorkManager entry point using the authoritative MDK preflight and app-owned sweep. */
    constructor(
        appContext: Context,
        params: WorkerParameters,
    ) : this(appContext, params, null, null)

    /** Test seam for account reads and sweep execution without opening the native root. */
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
    override suspend fun doWork(): Result {
        var visited = false
        val result =
            runBackgroundAccountWorker(
                applicationContext = applicationContext,
                runtimeOverride = runtimeOverride,
                onFailure = { error -> if (BuildConfig.DEBUG) Log.w(TAG, "background sweep failed", error) },
            ) { app ->
                visited = true
                val override = sweepOverride
                if (override == null) {
                    app.appState.sweepExpiredDisappearingMessages()
                    app.appState.retentionWakes.afterSweep(app.appState)
                } else {
                    override(app)
                }
                true
            }

        if (!visited && result == Result.success() && runtimeOverride == null) {
            // An ineligible cold start cannot rely on an Activity to retire its legacy periodic job.
            val manager = androidx.work.WorkManager.getInstance(applicationContext)
            if (manager.getWorkInfoByIdFlow(id).first()?.periodicityInfo != null) {
                manager.cancelWorkById(id).await()
            }
        }
        return result
    }

    companion object {
        private const val TAG = "DMSweepWorker"
    }
}
