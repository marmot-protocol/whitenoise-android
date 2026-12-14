package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

private const val TIMER_NAME = "disappearing_message_sweep"
private const val WORK_NAME = "disappearing_message_sweep_run"
private val minGap = TimeUnit.MINUTES.toMillis(1)
private val retryGap = TimeUnit.MINUTES.toMillis(15)

/**
 * Unknown deadlines get a retry, while an authoritative empty result contributes no wake.
 * Accounts ineligible for background sweeps back off overdue deadlines to [retryGap] instead of spinning every minute.
 */
internal suspend fun earliestRetentionDeadline(
    accounts: List<AccountSummaryFfi>,
    now: Long,
    eligible: (AccountSummaryFfi) -> Boolean = { true },
    read: suspend (String) -> Long?,
): Long? =
    accounts
        .filter { it.isSignedInSigningAccount() }
        .mapNotNull { account ->
            runCatchingCancellable { read(account.label) }.fold(
                onSuccess = { due ->
                    when {
                        due == null -> null
                        eligible(account) -> due
                        else -> maxOf(due, now + retryGap)
                    }
                },
                onFailure = { now + retryGap },
            )
        }.minOrNull()

/**
 * Owns only the WorkManager timer. MDK accounts for unread anchors, older policies, and clock skew.
 * Serializing reads and writes prevents a slow, older inventory from winning over a new schedule.
 */
internal class RetentionWakeSchedule(
    private val context: Context,
) {
    private val revisions = MutableStateFlow(0L)
    private val mutex = Mutex()

    private val retryAfter = mutableMapOf<String, Long>()

    /** Ask again after writes, even when no foreground chat is collecting timeline changes. */
    fun invalidate() = revisions.update { it + 1 }

    /** Only the account that failed is delayed. Repeated failures do not slide its retry window. */
    fun pruneFailed(
        account: String,
        now: Long = System.currentTimeMillis(),
    ) {
        synchronized(retryAfter) {
            if ((retryAfter[account] ?: 0L) <= now) retryAfter[account] = now + retryGap
        }
        invalidate()
    }

    /** A healthy account's overdue expiry must win over another account's backoff. */
    internal fun boundedDeadline(
        account: String,
        due: Long,
    ): Long = synchronized(retryAfter) { maxOf(due, retryAfter[account] ?: 0L) }

    /** Sync, local writes, linked device updates and restored history can change the oldest pinned expiry. */
    fun onEvent(event: MarmotEventFfi) {
        when (event) {
            is MarmotEventFfi.MessageReceived,
            is MarmotEventFfi.GroupEvent,
            is MarmotEventFfi.GroupStateUpdated,
            is MarmotEventFfi.GroupJoined,
            is MarmotEventFfi.ProjectionUpdated,
            is MarmotEventFfi.ChatHistoryImportsChanged,
            is MarmotEventFfi.RecoveryStatusChanged,
            -> invalidate()
            else -> Unit
        }
    }

    /** The account inventory is authoritative even in a process started by a background receiver. */
    suspend fun observe(app: WhiteNoiseAppState) {
        observe(app.authoritativeAccounts, revisions, app.accountSetup::eligible, app::readDeadline)
    }

    /** Coalesce a burst of events without postponing reads indefinitely on a busy account. */
    internal suspend fun observe(
        accounts: StateFlow<List<AccountSummaryFfi>?>,
        changes: Flow<Long>,
        eligible: (AccountSummaryFfi) -> Boolean = { true },
        read: suspend (String) -> Long?,
    ) {
        val triggers = changes.onEach { if (it != 0L) delay(TimeUnit.SECONDS.toMillis(2)) }
        accounts
            .combine(triggers) { rows, _ -> rows }
            .filterNotNull()
            .conflate()
            .onEach { reconcile(accounts, eligible = eligible, read = read) }
            .retryWhen { cause, _ ->
                if (cause !is Exception) return@retryWhen false
                Log.w("RetentionWake", "Will retry scheduling retention cleanup")
                delay(minGap)
                true
            }.collect {}
    }

    /** Commit the next timer before giving up the worker’s process lease. */
    suspend fun afterSweep(state: WhiteNoiseAppState) =
        withContext(Dispatchers.IO) {
            reconcile(
                state.authoritativeAccounts,
                completing = true,
                eligible = state.accountSetup::eligible,
            ) { state.readDeadline(it) }
        }

    /** A storage error in scheduling must never turn a committed notification reply into a resend. */
    suspend fun afterBackgroundChange(state: WhiteNoiseAppState) {
        runCatchingCancellable {
            withContext(Dispatchers.IO) {
                reconcile(
                    state.authoritativeAccounts,
                    eligible = state.accountSetup::eligible,
                ) { state.readDeadline(it) }
            }
        }.onFailure { invalidate() }
    }

    /** A cold or changing inventory needs a durable retry, even after consuming the last timer. */
    private suspend fun reconcile(
        accounts: StateFlow<List<AccountSummaryFfi>?>,
        completing: Boolean = false,
        eligible: (AccountSummaryFfi) -> Boolean = { true },
        read: suspend (String) -> Long?,
    ) = mutex.withLock {
        val snapshot = accounts.value
        val now = System.currentTimeMillis()
        val deadline =
            snapshot?.let { rows ->
                val owners = rows.filter { it.isSignedInSigningAccount() }.map { it.label }.toSet()
                synchronized(retryAfter) { retryAfter.keys.retainAll(owners) }
                earliestRetentionDeadline(rows, now, eligible) { account ->
                    read(account)?.let { boundedDeadline(account, it) }
                }
            }
        val safe = if (snapshot == null || accounts.value != snapshot) now + retryGap else deadline
        applyDeadline(safe, System.currentTimeMillis(), completing)
    }

    /** Keep an earlier one-shot wake. MDK returns a fresh “now” for every overdue read. */
    internal suspend fun applyDeadline(
        deadline: Long?,
        now: Long,
        completing: Boolean = false,
    ) {
        val manager = WorkManager.getInstance(context)
        val pending = manager.getWorkInfosForUniqueWorkFlow(TIMER_NAME).first().filterNot { it.state.isFinished }
        if (deadline == null) {
            if (pending.isNotEmpty()) manager.cancelUniqueWork(TIMER_NAME).await()
            return
        }
        val target = deadline.coerceIn(now + minGap, now + TimeUnit.DAYS.toMillis(365))
        val current = pending.singleOrNull()
        if (current != null && current.periodicityInfo == null) {
            val running = current.state == WorkInfo.State.RUNNING && !completing
            val scheduled = current.nextScheduleTimeMillis <= target || "expiry-$deadline" in current.tags
            if (running || (current.state == WorkInfo.State.ENQUEUED && scheduled)) return
        }
        val timer =
            OneTimeWorkRequestBuilder<RetentionDeadlineWorker>()
                .setInitialDelay(target - now, TimeUnit.MILLISECONDS)
                .addTag("expiry-$deadline")
                .build()
        manager.enqueueUniqueWork(TIMER_NAME, ExistingWorkPolicy.REPLACE, timer).await()
    }
}

/** The native deadline uses Unix milliseconds and null means no pending work. */
private suspend fun WhiteNoiseAppState.readDeadline(account: String): Long? =
    marmotIo {
        nextRetentionSweepDue(account, System.currentTimeMillis().toULong())
            .dueAtMs
            ?.coerceAtMost(Long.MAX_VALUE.toULong())
            ?.toLong()
    }

/** Separate timer from execution so changing a deadline cannot cancel an admitted sweep or its media cleanup. */
class RetentionDeadlineWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    /** Hand the wake to the existing authoritative account preflight before completing this timer. */
    override suspend fun doWork(): Result =
        runCatchingCancellable {
            val work = OneTimeWorkRequestBuilder<DisappearingMessageSweepWorker>().build()
            WorkManager
                .getInstance(applicationContext)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, work)
                .await()
            Result.success()
        }.getOrElse { Result.retry() }
}
