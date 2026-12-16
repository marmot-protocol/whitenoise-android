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
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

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

/**
 * Resolves whether at least one eligible signed-in account has history backups enabled.
 * Returns true as soon as any eligible account is enabled, false when every eligible account is definitively
 * disabled or unavailable, and null when no account is known-enabled and at least one read was uncertain.
 */
internal suspend fun hasAnyHistoryBackupEnabled(
    accounts: List<AccountSummaryFfi>,
    isAccountEligible: (AccountSummaryFfi) -> Boolean = { true },
    readBackupEnabled: suspend (String) -> Boolean?,
): Boolean? {
    var unknown = false
    for (account in accounts) {
        if (!account.isSignedInSigningAccount() || !isAccountEligible(account)) continue
        when (readBackupEnabled(account.label)) {
            true -> return true
            null -> unknown = true
            false -> Unit
        }
    }
    return if (unknown) null else false
}

/**
 * Determines periodic backup schedule eligibility: an unknown inventory preserves the schedule, an authoritative
 * signed-out inventory cancels immediately, and signed-in inventories wait for [schedulingReleased] before
 * querying MDK backup settings.
 */
internal suspend fun resolveHistoryBackupEligibility(
    accounts: List<AccountSummaryFfi>?,
    schedulingReleased: Boolean,
    isAccountEligible: (AccountSummaryFfi) -> Boolean = { true },
    readBackupEnabled: suspend (String) -> Boolean?,
): Boolean? =
    when {
        accounts == null -> null
        !hasSignedInAccount(accounts) -> false
        !schedulingReleased -> null
        else -> hasAnyHistoryBackupEnabled(accounts, isAccountEligible, readBackupEnabled)
    }

/**
 * Gives MDK's account history backups a regular chance to run while the device is charging on an unmetered network
 * (#3655, #5400). Scheduled only while at least one eligible signed-in account has history backups enabled; visits
 * run directly against [BackgroundAccountWorkerRuntime] without constructing app state or starting the notification
 * runtime. Stopping the work (constraints lost, runtime closed) detaches the wait; MDK settles any admitted pass.
 */
class HistoryBackupWorker : CoroutineWorker {
    private val runtimeOverride: BackgroundAccountWorkerRuntime?
    private val reportConditionsOverride: (suspend (MarmotInterface) -> Boolean)?
    private val passBudgetMillis: Long

    /** WorkManager entry point running due backups directly against the lightweight background runtime. */
    constructor(
        appContext: Context,
        params: WorkerParameters,
    ) : this(appContext, params, null, null, PASS_BUDGET_MILLIS)

    /** Test seam for injecting the background runtime, condition reporter, and budget without native storage. */
    internal constructor(
        appContext: Context,
        params: WorkerParameters,
        runtimeOverride: BackgroundAccountWorkerRuntime? = null,
        reportConditionsOverride: (suspend (MarmotInterface) -> Boolean)? = null,
        passBudgetMillis: Long = PASS_BUDGET_MILLIS,
    ) : super(appContext, params) {
        this.runtimeOverride = runtimeOverride
        this.reportConditionsOverride = reportConditionsOverride
        this.passBudgetMillis = passBudgetMillis
    }

    /** Runs due backup passes for enabled accounts, retries unsettled visits, and self-cancels when backups are off. */
    override suspend fun doWork(): Result {
        val app = applicationContext as? WhiteNoiseApplication
        return if (app == null) Result.success() else runBackupWorkerVisit(app)
    }

    /** Executes one lightweight backup visit and translates its outcome into a WorkManager result. */
    private suspend fun runBackupWorkerVisit(app: WhiteNoiseApplication): Result {
        val revisionBeforeVisit = HistoryBackupScheduleSignals.revisions.value
        val reportConditions =
            reportConditionsOverride ?: { marmot ->
                HistoryBackupConditions.reportNow(marmot) { applicationContext.readHistoryBackupFacts() }
            }
        val outcome =
            runCatchingCancellable {
                val runtime = runtimeOverride ?: app.backgroundAccountWorkerRuntime
                runtime.visitWithRuntime<HistoryBackupVisitOutcome>(skipped = HistoryBackupVisitOutcome.NotNeeded) {
                    runDueHistoryBackups(
                        marmot = it.marmot,
                        accounts = it.accounts,
                        budgetMillis = passBudgetMillis,
                        reportConditions = reportConditions,
                    )
                }
            }.onFailure { Log.w(TAG, "backup_visit_failed ${it.javaClass.simpleName}") }
                .getOrDefault(HistoryBackupVisitOutcome.Retry)
        return when (outcome) {
            HistoryBackupVisitOutcome.NotNeeded -> {
                retireScheduleIfNotNeeded(app, revisionBeforeVisit)
                Result.success()
            }
            HistoryBackupVisitOutcome.Settled -> Result.success()
            HistoryBackupVisitOutcome.Retry -> Result.retry()
        }
    }

    /**
     * Cancels a stale periodic schedule directly on cold or headless processes when no backup-state signal arrived
     * during the visit. When the live foreground observer already owns scheduling, invalidates it instead so both
     * paths cannot drift out of sync.
     */
    private suspend fun retireScheduleIfNotNeeded(
        app: WhiteNoiseApplication,
        revisionBeforeVisit: Long,
    ) {
        withContext(NonCancellable) {
            var delegateToLiveObserver = false
            HistoryBackupScheduleSignals.scheduleMutex.withLock {
                if (app.initializedAppState() != null && app.isHistoryBackupSchedulingReleased) {
                    delegateToLiveObserver = true
                } else if (HistoryBackupScheduleSignals.revisions.value == revisionBeforeVisit) {
                    runCatchingCancellable { reconcileSchedule(applicationContext, eligible = false).await() }
                        .onFailure { Log.w(TAG, "backup_cancel_failed ${it.javaClass.simpleName}") }
                }
            }
            if (delegateToLiveObserver) HistoryBackupScheduleSignals.invalidate()
        }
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
         * Reconciles persisted backup work from the authoritative account list and MDK's per-account backup settings.
         * Cancels immediately when the last signing account leaves, preserves the schedule when inventory or backup
         * settings are unknown, and defers settings queries and new work until the first-frame handoff.
         */
        internal suspend fun observeAccountInventory(
            context: Context,
            authoritativeAccounts: Flow<List<AccountSummaryFfi>?>,
            schedulingReleased: Flow<Boolean>,
            revisions: Flow<Long> = HistoryBackupScheduleSignals.revisions,
            isAccountEligible: (AccountSummaryFfi) -> Boolean = { true },
            readBackupEnabled: suspend (String) -> Boolean?,
        ) = observePeriodicWorkEligibility(
            eligibility =
                combine(authoritativeAccounts, schedulingReleased, revisions) { accounts, released, _ ->
                    accounts to released
                }.conflate()
                    .map { (accounts, released) ->
                        resolveHistoryBackupEligibility(
                            accounts = accounts,
                            schedulingReleased = released,
                            isAccountEligible = isAccountEligible,
                            readBackupEnabled = readBackupEnabled,
                        )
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
