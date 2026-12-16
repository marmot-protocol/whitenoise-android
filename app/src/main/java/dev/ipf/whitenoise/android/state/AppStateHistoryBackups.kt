package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.BackupHistoryAvailabilityFfi
import dev.ipf.marmotkit.BackupRestoreStatusFfi
import dev.ipf.marmotkit.BackupSettingsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RecoveryWordsFfi
import dev.ipf.whitenoise.android.ui.onboarding.setup.requiresSetup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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

    /** Submits the answers in the order requested by MarmotKit. */
    override suspend fun confirmWords(answers: List<String>) {
        call { confirmRecoveryWords(account, answers) }
        onSettingsChanged()
    }

    /** Clears any unfinished setup for the captured account. */
    override suspend fun forgetWords() = withContext(dispatcher) { marmot.cancelRecoveryWords(account) }

    /** Stops future backups while retaining existing archives. */
    override suspend fun turnOff() {
        call { turnOffBackups(account) }
        onSettingsChanged()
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
    override suspend fun followRestore(onStatus: (BackupRestoreStatusFfi) -> Unit) =
        call {
            // Acquisition, reads and close all enter the binding off the main thread; a cancelled acquisition still
            // returns its subscription so it is closed.
            val watch = withContext(NonCancellable) { watchBackupRestore(account) }
            try {
                watch.snapshot()?.let(onStatus)
                while (isCurrent()) onStatus(watch.next() ?: break)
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
    /** No signed-in signing account has history backups enabled; periodic wakes can be cancelled. */
    data object NotNeeded : HistoryBackupVisitOutcome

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
): Boolean? =
    runCatchingCancellable {
        withContext(Dispatchers.IO) { marmot.backupSettings(account).enabled }
    }.fold(
        onSuccess = { it },
        onFailure = { error ->
            if (historyBackupProblem(error) == HistoryBackupProblem.Unavailable) false else null
        },
    )

/**
 * One background visit (#3655, #5400): inspects eligible signing accounts directly against [marmot] without starting
 * [WhiteNoiseAppState] or the notification runtime. Reports device conditions and runs due passes only for accounts
 * with backups enabled. A pass outliving [budgetMillis] is detached, not cancelled in MDK, and retried next visit.
 */
internal suspend fun runDueHistoryBackups(
    marmot: MarmotInterface,
    accounts: List<AccountSummaryFfi>,
    budgetMillis: Long,
    reportConditions: suspend (MarmotInterface) -> Boolean,
): HistoryBackupVisitOutcome {
    val enabled = mutableListOf<String>()
    var uncertain = false
    for (account in accounts) {
        if (!account.isSignedInSigningAccount()) continue
        when (readAccountBackupVisitState(marmot, account.label)) {
            true -> enabled += account.label
            false -> Unit
            null -> uncertain = true
        }
    }
    return when {
        enabled.isEmpty() && uncertain -> HistoryBackupVisitOutcome.Retry
        enabled.isEmpty() -> HistoryBackupVisitOutcome.NotNeeded
        // MDK admits no pass until it holds the facts; never run on the closed default.
        !reportConditions(marmot) -> HistoryBackupVisitOutcome.Retry
        else -> {
            val settled =
                runDueHistoryBackupPasses(enabled, budgetMillis) { account ->
                    withContext(Dispatchers.IO) { marmot.runDueBackupPass(account) }
                }
            if (settled && !uncertain) HistoryBackupVisitOutcome.Settled else HistoryBackupVisitOutcome.Retry
        }
    }
}

/**
 * Checks whether [account] has completed onboarding and has history backups enabled directly against [marmot].
 * Returns false when onboarding is incomplete or backups are off/unavailable, and null on transient read failures.
 */
private suspend fun readAccountBackupVisitState(
    marmot: MarmotInterface,
    account: String,
): Boolean? {
    val recoveryRequired =
        runCatchingCancellable {
            withContext(Dispatchers.IO) { marmot.onboardingRecoveryRequired(account) }
        }.getOrNull()
    val snapshot =
        if (recoveryRequired == false) {
            runCatchingCancellable {
                withContext(Dispatchers.IO) { marmot.onboardingSnapshot(account) }
            }
        } else {
            null
        }
    return when {
        recoveryRequired == null -> null
        recoveryRequired -> false
        snapshot == null || snapshot.isFailure -> null
        snapshot.getOrNull()?.requiresSetup() == true -> false
        else -> readHistoryBackupEnabled(marmot, account)
    }
}

/** Runs [pass] for each account within one shared budget; true only when every pass settled in time. */
internal suspend fun runDueHistoryBackupPasses(
    accounts: List<String>,
    budgetMillis: Long,
    pass: suspend (String) -> Unit,
): Boolean {
    var settled = true
    val finished =
        withTimeoutOrNull(budgetMillis) {
            for (account in accounts) {
                if (runCatchingCancellable { pass(account) }.isFailure) settled = false
            }
        }
    return finished != null && settled
}
