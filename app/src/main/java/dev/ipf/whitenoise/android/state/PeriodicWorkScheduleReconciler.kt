package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.Operation
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.await
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Observes a nullable eligibility stream and reconciles a periodic WorkManager job whenever the
 * definitive eligibility changes, retrying transient scheduling errors after one minute.
 */
internal suspend fun observePeriodicWorkEligibility(
    eligibility: Flow<Boolean?>,
    logTag: String,
    retryMessage: String,
    reconcile: (Boolean) -> Operation,
) {
    eligibility
        .filterNotNull()
        .distinctUntilChanged()
        .onEach { eligible -> reconcile(eligible).await() }
        .retryWhen { error, _ ->
            if (error !is Exception) return@retryWhen false
            Log.w(logTag, retryMessage)
            delay(TimeUnit.MINUTES.toMillis(1))
            true
        }.collect()
}

/** Cancels [uniqueWorkName] when ineligible, or enqueues [buildRequest] under [policy]. */
internal fun reconcilePeriodicWork(
    context: Context,
    uniqueWorkName: String,
    eligible: Boolean,
    policy: ExistingPeriodicWorkPolicy,
    buildRequest: () -> PeriodicWorkRequest,
): Operation {
    val manager = WorkManager.getInstance(context.applicationContext)
    return if (!eligible) {
        manager.cancelUniqueWork(uniqueWorkName)
    } else {
        manager.enqueueUniquePeriodicWork(uniqueWorkName, policy, buildRequest())
    }
}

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
