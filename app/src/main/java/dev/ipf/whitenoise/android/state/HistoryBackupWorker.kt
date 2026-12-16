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
import androidx.work.await
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Test seam for running one background history backup visit. */
internal typealias PerformHistoryBackupVisit = suspend (WhiteNoiseApplication) -> HistoryBackupVisitOutcome

/** Signals and serialization shared between backup schedule observers and background worker self-cancellation. */
internal object HistoryBackupScheduleSignals {
    private val mutableRevisions = MutableStateFlow(0L)
    val revisions: StateFlow<Long> = mutableRevisions.asStateFlow()
    internal val scheduleMutex = Mutex()

    /** Requests a fresh backup-settings eligibility check for the periodic backup schedule. */
    fun invalidate() {
        mutableRevisions.update { it + 1 }
    }
}

/** Schedule evaluation outcome for periodic history backup work. */
internal sealed interface HistoryBackupScheduleDecision {
    /** At least one eligible signed-in account has history backups enabled. */
    data object Schedule : HistoryBackupScheduleDecision

    /** No eligible signed-in account has history backups enabled. */
    data object Cancel : HistoryBackupScheduleDecision

    /** Inventory is unknown or first-frame scheduling has not been released yet; keep current schedule. */
    data object Defer : HistoryBackupScheduleDecision

    /** At least one setup or backup-settings read failed transiently; preserve schedule and retry with backoff. */
    data object RetryUnknown : HistoryBackupScheduleDecision
}

/**
 * Resolves whether at least one eligible signed-in account has history backups enabled.
 * Returns true as soon as any eligible account is enabled, false when every eligible account is definitively
 * disabled or unavailable, and null when no account is known-enabled and at least one setup or settings read failed.
 */
internal suspend fun hasAnyHistoryBackupEnabled(
    accounts: List<AccountSummaryFfi>,
    setupEligibility: suspend (AccountSummaryFfi) -> Boolean? = { true },
    readBackupEnabled: suspend (String) -> Boolean?,
): Boolean? {
    var unknown = false
    for (account in accounts) {
        if (!account.isSignedInSigningAccount()) continue
        when (setupEligibility(account)) {
            null -> unknown = true
            false -> Unit
            true ->
                when (readBackupEnabled(account.label)) {
                    true -> return true
                    null -> unknown = true
                    false -> Unit
                }
        }
    }
    return if (unknown) null else false
}

/**
 * Determines periodic backup schedule eligibility: an unknown inventory defers, an authoritative signed-out
 * inventory cancels immediately, signed-in inventories wait for [schedulingReleased], and transient setup or
 * backup-settings read failures request a bounded delayed re-check while preserving any existing schedule.
 */
internal suspend fun resolveHistoryBackupScheduleDecision(
    accounts: List<AccountSummaryFfi>?,
    schedulingReleased: Boolean,
    setupEligibility: suspend (AccountSummaryFfi) -> Boolean? = { true },
    readBackupEnabled: suspend (String) -> Boolean?,
): HistoryBackupScheduleDecision =
    when {
        accounts == null -> HistoryBackupScheduleDecision.Defer
        !hasSignedInAccount(accounts) -> HistoryBackupScheduleDecision.Cancel
        !schedulingReleased -> HistoryBackupScheduleDecision.Defer
        else ->
            when (hasAnyHistoryBackupEnabled(accounts, setupEligibility, readBackupEnabled)) {
                true -> HistoryBackupScheduleDecision.Schedule
                false -> HistoryBackupScheduleDecision.Cancel
                null -> HistoryBackupScheduleDecision.RetryUnknown
            }
    }

/**
 * Gives MDK's account history backups a regular chance to run while the device is charging on an unmetered network
 * (#3655, #5400). Scheduled only while at least one eligible signed-in account has history backups enabled, so
 * installs with backups off never wake periodically. Cold visits preflight account inventory via
 * [BackgroundAccountWorkerRuntime] before constructing app state and self-cancel stale work when backups are off.
 */
class HistoryBackupWorker : CoroutineWorker {
    private val visitOverride: PerformHistoryBackupVisit?
    private val runtimeOverride: BackgroundAccountWorkerRuntime?

    /** WorkManager entry point using the cold account preflight and app-owned backup visit. */
    constructor(
        appContext: Context,
        params: WorkerParameters,
    ) : this(appContext, params, null, null)

    /** Test seam for injecting the background runtime and visit execution without native storage. */
    internal constructor(
        appContext: Context,
        params: WorkerParameters,
        visitOverride: PerformHistoryBackupVisit? = null,
        runtimeOverride: BackgroundAccountWorkerRuntime? = null,
    ) : super(appContext, params) {
        this.visitOverride = visitOverride
        this.runtimeOverride = runtimeOverride
    }

    /** Runs due backup passes for enabled accounts, retries unsettled visits, and self-cancels when backups are off. */
    override suspend fun doWork(): Result {
        val app = applicationContext as? WhiteNoiseApplication
        return if (app == null) Result.success() else runBackupWorkerVisit(app)
    }

    /** Executes preflighted backup visits, rechecking if a schedule invalidation raced before retirement. */
    private suspend fun runBackupWorkerVisit(app: WhiteNoiseApplication): Result {
        var result: Result = Result.retry()
        var settled = false
        for (attempt in 0 until MAX_VISIT_ATTEMPTS) {
            when (val outcome = executeBackupVisit(app)) {
                is HistoryBackupVisitOutcome.NotNeeded ->
                    when (retireScheduleIfNotNeeded(app, outcome.observedRevision)) {
                        RetireOutcome.Retired -> {
                            result = Result.success()
                            settled = true
                        }
                        RetireOutcome.Retry -> {
                            result = Result.retry()
                            settled = true
                        }
                        RetireOutcome.Recheck -> Unit
                    }
                HistoryBackupVisitOutcome.Settled -> {
                    result = Result.success()
                    settled = true
                }
                HistoryBackupVisitOutcome.Retry -> {
                    result = Result.retry()
                    settled = true
                }
            }
            if (settled) break
        }
        return result
    }

    /** Runs one preflighted backup visit, capturing preflight revision for signed-out skips. */
    private suspend fun executeBackupVisit(app: WhiteNoiseApplication): HistoryBackupVisitOutcome {
        val preflightRevision = HistoryBackupScheduleSignals.revisions.value
        return runCatchingCancellable {
            val runtime = runtimeOverride ?: app.backgroundAccountWorkerRuntime
            runtime.visit<HistoryBackupVisitOutcome>(
                skipped = HistoryBackupVisitOutcome.NotNeeded(preflightRevision),
            ) {
                withContext(Dispatchers.Main.immediate) {
                    visitOverride?.invoke(app) ?: app.appState.runDueHistoryBackups(PASS_BUDGET_MILLIS)
                }
            }
        }.onFailure { Log.w(TAG, "backup_visit_failed ${it.javaClass.simpleName}") }
            .getOrDefault(HistoryBackupVisitOutcome.Retry)
    }

    /**
     * Cancels a stale periodic schedule directly on cold or headless processes when no backup-state signal arrived
     * after [observedRevision]. Requests a recheck when an invalidation raced before retirement while the live
     * foreground observer is still deferred, retries when cancellation fails, and delegates once released.
     */
    private suspend fun retireScheduleIfNotNeeded(
        app: WhiteNoiseApplication,
        observedRevision: Long,
    ): RetireOutcome =
        withContext(NonCancellable) {
            var delegateToLiveObserver = false
            val outcome =
                HistoryBackupScheduleSignals.scheduleMutex.withLock {
                    when {
                        app.initializedAppState() != null && app.isHistoryBackupSchedulingReleased -> {
                            delegateToLiveObserver = true
                            RetireOutcome.Retired
                        }
                        HistoryBackupScheduleSignals.revisions.value != observedRevision -> RetireOutcome.Recheck
                        else -> {
                            val cancelled =
                                runCatchingCancellable {
                                    reconcileSchedule(applicationContext, eligible = false).await()
                                }.onFailure { Log.w(TAG, "backup_cancel_failed ${it.javaClass.simpleName}") }
                                    .isSuccess
                            if (cancelled) RetireOutcome.Retired else RetireOutcome.Retry
                        }
                    }
                }
            if (delegateToLiveObserver) HistoryBackupScheduleSignals.invalidate()
            outcome
        }

    private enum class RetireOutcome {
        Retired,
        Recheck,
        Retry,
    }

    companion object {
        private const val TAG = "HistoryBackupWorker"
        private const val UNIQUE_WORK_NAME = "history_backup"
        private const val MAX_VISIT_ATTEMPTS = 3

        /** MDK writes at most daily; a twice-daily visit catches a due pass soon after it becomes due. */
        private const val VISIT_INTERVAL_HOURS = 12L

        /** Stays under WorkManager's ten-minute execution limit. */
        private const val PASS_BUDGET_MILLIS = 8L * 60L * 1000L

        /** Bounded retry delays for transient setup or backup-settings read failures while preserving the schedule. */
        internal val DEFAULT_UNKNOWN_RETRY_DELAYS_MILLIS: List<Long> =
            listOf(
                TimeUnit.SECONDS.toMillis(30),
                TimeUnit.MINUTES.toMillis(1),
                TimeUnit.MINUTES.toMillis(2),
                TimeUnit.MINUTES.toMillis(5),
                TimeUnit.MINUTES.toMillis(15),
            )

        /** Limits visits to charging devices on unmetered networks with sufficient battery. */
        internal fun constraints(): Constraints =
            Constraints
                .Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresCharging(true)
                .setRequiresBatteryNotLow(true)
                .build()

        /**
         * Reconciles persisted backup work from the authoritative account list and MDK's per-account backup settings.
         * Cancels immediately when the last signing account leaves, preserves the schedule and retries with bounded
         * backoff when setup or backup settings are transiently unreadable, and defers reads until the first frame.
         */
        @OptIn(ExperimentalCoroutinesApi::class)
        internal suspend fun observeAccountInventory(
            context: Context,
            authoritativeAccounts: Flow<List<AccountSummaryFfi>?>,
            schedulingReleased: Flow<Boolean>,
            revisions: Flow<Long> = HistoryBackupScheduleSignals.revisions,
            setupEligibility: suspend (AccountSummaryFfi) -> Boolean? = { true },
            readBackupEnabled: suspend (String) -> Boolean?,
        ) = observePeriodicWorkEligibility(
            eligibility =
                combine(authoritativeAccounts, schedulingReleased, revisions) { accounts, released, _ ->
                    accounts to released
                }.conflate()
                    .transformLatest { (accounts, released) ->
                        var attempt = 0
                        var keepChecking = true
                        while (keepChecking) {
                            when (
                                resolveHistoryBackupScheduleDecision(
                                    accounts = accounts,
                                    schedulingReleased = released,
                                    setupEligibility = setupEligibility,
                                    readBackupEnabled = readBackupEnabled,
                                )
                            ) {
                                HistoryBackupScheduleDecision.Schedule -> {
                                    emit(true)
                                    keepChecking = false
                                }
                                HistoryBackupScheduleDecision.Cancel -> {
                                    emit(false)
                                    keepChecking = false
                                }
                                HistoryBackupScheduleDecision.Defer -> keepChecking = false
                                HistoryBackupScheduleDecision.RetryUnknown -> {
                                    val waitMillis = DEFAULT_UNKNOWN_RETRY_DELAYS_MILLIS.getOrNull(attempt)
                                    if (waitMillis == null) {
                                        keepChecking = false
                                    } else {
                                        attempt += 1
                                        delay(waitMillis)
                                    }
                                }
                            }
                        }
                    },
            logTag = TAG,
            retryMessage = "backup scheduling will retry",
            reconcile = { eligible ->
                HistoryBackupScheduleSignals.scheduleMutex.withLock {
                    reconcileSchedule(context, eligible).await()
                }
            },
        )

        /** Keeps the cadence when any account has backups enabled or cancels the unique job when none do. */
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
