package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.BackupHistoryAvailabilityFfi
import dev.ipf.marmotkit.BackupRestoreStatusFfi
import dev.ipf.marmotkit.BackupSettingsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RecoveryWordsFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Captures the active account and runtime for history backups; null without an eligible account or runtime. */
internal fun WhiteNoiseAppState.historyBackupsAccess(): HistoryBackupsAccess? {
    val account = activeAccountRef?.takeIf { signedInAccountEligible(it) }
    // One capture binds the runtime and its generation together; the owner check reads both.
    val owner = captureHostPerformanceRuntimeOwner()
    if (account == null || owner == null) return null
    return NativeHistoryBackupsAccess(
        account = account,
        marmot = owner.runtime.marmot,
        owns = {
            activeAccountRef == account && ownsHostPerformanceRuntimeOwner(owner) && signedInAccountEligible(account)
        },
        onSettingsChanged = HistoryBackupScheduleSignals::invalidate,
    )
}

internal class NativeHistoryBackupsAccess(
    private val account: String,
    private val marmot: MarmotInterface,
    private val owns: () -> Boolean,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onSettingsChanged: () -> Unit = {},
) : HistoryBackupsAccess {
    /** Checks whether the captured account and runtime still own the screen. */
    override fun isCurrent(): Boolean = owns()

    /** Reads the account’s enablement and writer role. */
    override suspend fun settings(): BackupSettingsFfi = call { backupSettings(account) }

    /** Starts setup and returns the words and confirmation positions. */
    override suspend fun beginWords(): RecoveryWordsFfi = call { beginRecoveryWords(account) }

    /** Submits the answers in the order requested by MarmotKit and invalidates backup scheduling if admitted. */
    override suspend fun confirmWords(answers: List<String>) {
        var admitted = false
        try {
            call {
                admitted = true
                confirmRecoveryWords(account, answers)
            }
        } finally {
            if (admitted) onSettingsChanged()
        }
    }

    /** Clears any unfinished setup for the captured account. */
    override suspend fun forgetWords() = withContext(dispatcher) { marmot.cancelRecoveryWords(account) }

    /** Stops future backups while retaining existing archives and invalidates backup scheduling if admitted. */
    override suspend fun turnOff() {
        var admitted = false
        try {
            call {
                admitted = true
                turnOffBackups(account)
            }
        } finally {
            if (admitted) onSettingsChanged()
        }
    }

    /** Starts a history-only restore and returns its initial status. */
    override suspend fun beginRestore(words: String): BackupRestoreStatusFfi =
        call {
            beginBackupRestore(account, words)
        }

    /** Requests cancellation of the specified restore operation. */
    override suspend fun cancelRestore(operation: String) {
        call { cancelBackupRestore(account, operation) }
    }

    /** Reads the latest restore state for the captured account. */
    override suspend fun restoreStatus(): BackupRestoreStatusFfi = call { backupRestoreStatus(account) }

    /** Delivers restore updates and closes the subscription when observation ends. */
    override suspend fun followRestore(onStatus: (status: BackupRestoreStatusFfi, isSnapshot: Boolean) -> Unit) =
        call {
            // Acquisition, reads and close all enter the binding off the main thread; a cancelled acquisition still
            // returns its subscription so it is closed.
            val watch = withContext(NonCancellable) { watchBackupRestore(account) }
            try {
                currentCoroutineContext().ensureActive()
                watch.snapshot()?.let { onStatus(it, true) }
                while (isCurrent()) onStatus(watch.next() ?: break, false)
            } finally {
                watch.close()
            }
        }

    /** Checks ownership and dispatches the native call away from the UI thread. */
    private suspend fun <T> call(block: suspend MarmotInterface.() -> T): T =
        withContext(dispatcher) {
            if (!isCurrent()) throw CancellationException("History backups owner retired")
            marmot.block()
        }
}

/**
 * MDK's private words-again hints for one chat this account is in: a restore found backed-up history for it before
 * this device joined, so entering the same recovery words again can bring that history in. Empty when there is
 * nothing to say, the account is not eligible, or the read fails; a hint is advice, never proof of content.
 */
internal suspend fun WhiteNoiseAppState.historyBackupHints(
    accountRef: String?,
    groupIdHex: String,
): List<BackupHistoryAvailabilityFfi> {
    val account = accountRef?.takeIf { signedInAccountEligible(it) } ?: return emptyList()
    return runCatchingCancellable { marmotIo { backupHistoryAvailability(account, groupIdHex) } }
        .getOrDefault(emptyList())
}

/** Outcome of one background history backup visit against MDK. */
internal sealed interface HistoryBackupVisitOutcome {
    /** No signed-in signing account has history backups enabled at [observedRevision]; periodic wakes can retire. */
    data class NotNeeded(
        val observedRevision: Long = HistoryBackupScheduleSignals.revisions.value,
    ) : HistoryBackupVisitOutcome

    /** Every enabled account's due backup pass settled within the visit budget. */
    data object Settled : HistoryBackupVisitOutcome

    /** Eligibility, condition reporting, or a due pass did not settle; retry on WorkManager backoff. */
    data object Retry : HistoryBackupVisitOutcome
}

/**
 * Reads whether [account] currently has history backups enabled in MDK. Returns false when backups are off or
 * unsupported by this build, and null when the runtime or roster state is unavailable so callers preserve any
 * existing schedule instead of cancelling on a transient failure.
 */
internal suspend fun WhiteNoiseAppState.readHistoryBackupEnabled(account: String): Boolean? {
    val marmot = retentionSweepRuntimeOrNull() ?: return null
    return readHistoryBackupEnabled(marmot, account)
}

/**
 * Reads whether [account] has history backups enabled directly from [marmot]. Returns false when disabled or
 * unsupported (`roster_unsupported`), and null on transient read failures.
 */
internal suspend fun readHistoryBackupEnabled(
    marmot: MarmotInterface,
    account: String,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): Boolean? =
    runCatchingCancellable {
        withContext(ioDispatcher) { marmot.backupSettings(account).enabled }
    }.fold(
        onSuccess = { it },
        onFailure = { error ->
            if (historyBackupProblem(error) == HistoryBackupProblem.Unavailable) false else null
        },
    )

/**
 * One background visit (#3655, #5400): starts the app runtime so receive ownership, privacy consent, attachment
 * policy, external signers, and live condition listeners stay intact while pinned MDK still starts account workers
 * on backup calls. Inspects per-account backup enablement, reports conditions and runs due passes only for enabled
 * accounts, and returns [HistoryBackupVisitOutcome.NotNeeded] when all eligible accounts have backups off so stale
 * periodic work can self-cancel. A pass outliving [budgetMillis] is detached, not cancelled in MDK.
 */
internal suspend fun WhiteNoiseAppState.runDueHistoryBackups(budgetMillis: Long): HistoryBackupVisitOutcome {
    ensureNotificationRuntimeStarted()
    val marmot = retentionSweepRuntimeOrNull()
    val authoritative = authoritativeAccounts.value
    return if (marmot == null || authoritative == null) {
        HistoryBackupVisitOutcome.Retry
    } else {
        runDueHistoryBackupsForRuntime(
            marmot = marmot,
            accounts = authoritative,
            setupEligibility = accountSetup.backupScheduleEligibility,
            budgetMillis = budgetMillis,
            reportConditions = HistoryBackupConditions::reportNow,
            runPass = { account -> runResumedHistoryBackupPass(marmot, account) },
        )
    }
}

/**
 * Evaluates enabled accounts on [marmot] after capturing the current schedule revision, reports conditions, and runs
 * due backup passes within [budgetMillis].
 */
@Suppress("LongParameterList") // The worker's native, scheduling and timeout boundaries are injectable for testing.
internal suspend fun runDueHistoryBackupsForRuntime(
    marmot: MarmotInterface,
    accounts: List<AccountSummaryFfi>,
    setupEligibility: suspend (AccountSummaryFfi) -> Boolean?,
    budgetMillis: Long,
    reportConditions: suspend (MarmotInterface) -> Boolean,
    readRevision: () -> Long = HistoryBackupScheduleSignals.revisions::value,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    runPass: suspend (String) -> Boolean = { account ->
        withContext(ioDispatcher) { marmot.runDueBackupPass(account) }
        true
    },
): HistoryBackupVisitOutcome {
    val observedRevision = readRevision()
    val (enabled, uncertain) = collectEnabledBackupAccounts(marmot, accounts, setupEligibility, ioDispatcher)
    return when {
        enabled.isEmpty() && uncertain -> HistoryBackupVisitOutcome.Retry
        enabled.isEmpty() -> HistoryBackupVisitOutcome.NotNeeded(observedRevision)
        // MDK admits no pass until it holds the facts; never run on the closed default.
        !reportConditions(marmot) -> HistoryBackupVisitOutcome.Retry
        else -> {
            val settled = runDueHistoryBackupPasses(enabled, budgetMillis, runPass)
            if (settled && !uncertain) HistoryBackupVisitOutcome.Settled else HistoryBackupVisitOutcome.Retry
        }
    }
}

/** Keeps the due pass awake from successful native resume until its waiter settles or is cancelled. */
internal suspend fun WhiteNoiseAppState.runResumedHistoryBackupPass(
    marmot: MarmotInterface,
    account: String,
): Boolean {
    // The setup read in this visit can recover eligibility without changing the account inventory.
    syncMaintenanceAccounts()
    return maintenanceLifecycle.withResumedAccount(marmot, account) {
        marmot.runDueBackupPass(account)
        true
    } ?: false
}

/** Collects eligible signed-in accounts with backups enabled and records whether any eligibility read failed. */
private suspend fun collectEnabledBackupAccounts(
    marmot: MarmotInterface,
    accounts: List<AccountSummaryFfi>,
    setupEligibility: suspend (AccountSummaryFfi) -> Boolean?,
    ioDispatcher: CoroutineDispatcher,
): Pair<List<String>, Boolean> {
    val enabled = mutableListOf<String>()
    var uncertain = false
    for (account in accounts) {
        if (!account.isSignedInSigningAccount()) continue
        val state =
            when (setupEligibility(account)) {
                null -> null
                false -> false
                true -> readHistoryBackupEnabled(marmot, account.label, ioDispatcher)
            }
        when (state) {
            true -> enabled += account.label
            null -> uncertain = true
            false -> Unit
        }
    }
    return enabled to uncertain
}

/** Runs [pass] for each account within one shared budget; true only when every pass settled in time. */
internal suspend fun runDueHistoryBackupPasses(
    accounts: List<String>,
    budgetMillis: Long,
    pass: suspend (String) -> Boolean,
): Boolean {
    var settled = true
    val finished =
        withTimeoutOrNull(budgetMillis) {
            for (account in accounts) {
                if (!runCatchingCancellable { pass(account) }.getOrDefault(false)) settled = false
            }
        }
    return finished != null && settled
}
