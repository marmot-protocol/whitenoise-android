package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.HistoryBackupScheduleSignals
import java.lang.ref.WeakReference
import java.util.Locale

/** Holds Compose-backed setup eligibility sets and monotonic readiness invalidations. */
internal class AccountSetupEligibilityState {
    private var pending by mutableStateOf(emptySet<String>())
    private var recoveryRequired by mutableStateOf(emptySet<String>())
    private var readFailed by mutableStateOf(emptySet<String>())
    private var confirmedReady = emptySet<String>()
    private var confirmedReadyEpoch = -1
    private var confirmedReadyRuntime: WeakReference<MarmotInterface>? = null
    private var invalidationEpochValue = 0L

    /** Monotonic epoch bumped on every readiness invalidation so stale reads cannot repopulate [confirmedReady]. */
    val invalidationEpoch: Long
        get() = synchronized(this) { invalidationEpochValue }

    /** Whether any key for an account requires explicit destructive recovery before resuming setup. */
    fun needsRecovery(
        account: String,
        keys: Set<String> = setOf(account),
    ): Boolean = synchronized(this) { keys.any { it in recoveryRequired } }

    /** Whether [account] is eligible for ordinary background and switcher surfaces. */
    fun eligible(account: AccountSummaryFfi): Boolean =
        synchronized(this) {
            val keys = accountSummaryKeys(account)
            keys.none { it in pending || it in recoveryRequired }
        }

    /** Whether the last setup check for an account failed transiently and must be reread. */
    fun isReadFailed(
        account: String,
        keys: Set<String> = setOf(account),
    ): Boolean = synchronized(this) { keys.any { it in readFailed } }

    /**
     * Whether [account] was already confirmed ready for the exact [runtimeGeneration] and [runtime] instance,
     * with no pending setup, recovery requirement, or read failure across any of its [keys].
     */
    fun isConfirmedReady(
        account: String,
        runtimeGeneration: Int,
        runtime: MarmotInterface,
        keys: Set<String> = setOf(account),
    ): Boolean =
        synchronized(this) {
            confirmedReadyEpoch == runtimeGeneration &&
                confirmedReadyRuntime?.get() === runtime &&
                keys.any { it in confirmedReady } &&
                keys.none { it in pending || it in recoveryRequired || it in readFailed }
        }

    /** Removes [account] from the confirmed-ready fast path and bumps [invalidationEpoch]. */
    fun invalidateReady(account: String) = invalidateReadyKeys(setOf(account))

    /** Removes [keys] (or every account when null) from the confirmed-ready fast path and bumps [invalidationEpoch]. */
    fun invalidateReadyKeys(keys: Set<String>? = null) {
        synchronized(this) {
            invalidationEpochValue += 1L
            confirmedReady = if (keys == null) emptySet() else confirmedReady - keys
        }
    }

    /** Returns three-valued backup scheduling eligibility: null triggers a reread after a transient failure. */
    fun backupScheduleEligibility(account: AccountSummaryFfi): Boolean? =
        synchronized(this) {
            val keys = accountSummaryKeys(account)
            when {
                keys.any { it in readFailed } -> null
                keys.any { it in pending || it in recoveryRequired } -> false
                else -> true
            }
        }

    /** Marks [keys] ready and caches confirmed-ready status only when [expectedEpoch] still matches. */
    fun markReady(
        keys: Set<String>,
        runtimeGeneration: Int? = null,
        runtime: MarmotInterface? = null,
        expectedEpoch: Long? = null,
    ): Boolean =
        synchronized(this) {
            val epochCurrent = expectedEpoch == null || expectedEpoch == invalidationEpochValue
            if (epochCurrent && runtimeGeneration != null && runtime != null) {
                if (confirmedReadyEpoch != runtimeGeneration || confirmedReadyRuntime?.get() !== runtime) {
                    confirmedReadyEpoch = runtimeGeneration
                    confirmedReadyRuntime = WeakReference(runtime)
                    confirmedReady = keys
                } else {
                    confirmedReady = confirmedReady + keys
                }
            }
            val updatedPending = if (epochCurrent) pending - keys else pending
            val updatedFailed = if (epochCurrent) readFailed - keys else readFailed
            val diff = pending != updatedPending || readFailed != updatedFailed
            pending = updatedPending
            readFailed = updatedFailed
            diff
        }

    /**
     * Applies an atomic eligibility transition and returns whether Compose-visible sets changed.
     * When [expectedEpoch] is older than [invalidationEpoch], stale bulk reads are rejected without clobbering
     * newer invalidations while still withdrawing any account the stale read observed as non-ready.
     */
    @Suppress("CyclomaticComplexMethod", "LongParameterList")
    fun applyEligibilityUpdate(
        nextPending: (Set<String>) -> Set<String> = { it },
        nextRecoveryRequired: (Set<String>) -> Set<String> = { it },
        nextReadFailed: (Set<String>) -> Set<String> = { it },
        confirmedReady: Set<String>? = null,
        confirmedRuntimeGeneration: Int? = null,
        confirmedRuntime: MarmotInterface? = null,
        invalidateConfirmedReady: Set<String> = emptySet(),
        bumpInvalidationEpoch: Boolean = false,
        expectedEpoch: Long? = null,
    ): Boolean =
        synchronized(this) {
            if (expectedEpoch != null && expectedEpoch != invalidationEpochValue) {
                val staleNonReady =
                    nextPending(emptySet()) + nextRecoveryRequired(emptySet()) + nextReadFailed(emptySet())
                if (staleNonReady.isNotEmpty()) {
                    this.confirmedReady = this.confirmedReady - staleNonReady
                }
                return@synchronized false
            }
            if (bumpInvalidationEpoch || invalidateConfirmedReady.isNotEmpty()) {
                invalidationEpochValue += 1L
            }
            val updatedPending = nextPending(pending)
            val updatedRecovery = nextRecoveryRequired(recoveryRequired)
            val updatedFailed = nextReadFailed(readFailed)
            val diff =
                pending != updatedPending ||
                    recoveryRequired != updatedRecovery ||
                    readFailed != updatedFailed
            pending = updatedPending
            recoveryRequired = updatedRecovery
            readFailed = updatedFailed
            if (invalidateConfirmedReady.isNotEmpty()) {
                this.confirmedReady = this.confirmedReady - invalidateConfirmedReady
            }
            if (confirmedReady != null) {
                if (confirmedRuntimeGeneration != null && confirmedRuntime != null) {
                    confirmedReadyEpoch = confirmedRuntimeGeneration
                    confirmedReadyRuntime = WeakReference(confirmedRuntime)
                    this.confirmedReady = confirmedReady - updatedPending - updatedRecovery - updatedFailed
                } else {
                    confirmedReadyEpoch = -1
                    confirmedReadyRuntime = null
                    this.confirmedReady = emptySet()
                }
            }
            diff
        }
}

/** Resolves all known label and hex-id keys for [account] across current inventory so label/id lookups agree. */
internal fun AccountSetupCoordinator.accountKeys(account: String): Set<String> {
    val keys = linkedSetOf(account)
    if (account.isNotBlank()) keys += account.lowercase(Locale.ROOT)
    appStateForBackupSetup.accounts
        .filter { it.label == account || it.accountIdHex.equals(account, ignoreCase = true) }
        .forEach { keys += accountSummaryKeys(it) }
    return keys
}

/** All non-blank key aliases (`label`, `accountIdHex`, lowercase hex) for one [AccountSummaryFfi]. */
internal fun accountSummaryKeys(account: AccountSummaryFfi): Set<String> =
    buildSet {
        if (account.label.isNotBlank()) add(account.label)
        if (account.accountIdHex.isNotBlank()) {
            add(account.accountIdHex)
            add(account.accountIdHex.lowercase(Locale.ROOT))
        }
    }

/**
 * Invalidates confirmed-ready state BEFORE MDK persists an onboarding checkpoint so cancellation before [open]
 * can never leave a stale fast-path entry. When [account] is known upfront, also marks its keys pending immediately.
 */
internal fun AccountSetupCoordinator.prepareBeforeCheckpointPersistence(account: String? = null) {
    if (account != null) {
        markPendingForAccount(account)
    } else {
        eligibilityState.invalidateReadyKeys(null)
    }
}

/** Marks every key alias for [account] pending and withdraws confirmed-ready status. */
internal fun AccountSetupCoordinator.markPendingForAccount(account: String) {
    val keys = accountKeys(account)
    updateEligibility(
        nextPending = { it + keys },
        nextReadFailed = { it - keys },
        invalidateConfirmedReady = keys,
        bumpInvalidationEpoch = true,
    )
}

/** Clears speculative pending status after legacy onboarding refusal while keeping confirmed-ready invalidated. */
internal fun AccountSetupCoordinator.clearPendingKeepingReadyInvalidated(account: String) {
    val keys = accountKeys(account)
    updateEligibility(
        nextPending = { it - keys },
        invalidateConfirmedReady = keys,
        bumpInvalidationEpoch = true,
    )
}

/** Marks every key alias for [account] as read-failed and withdraws confirmed-ready status. */
internal fun AccountSetupCoordinator.markReadFailedForAccount(account: String) {
    val keys = accountKeys(account)
    updateEligibility(
        nextPending = { it + keys },
        nextReadFailed = { it + keys },
        invalidateConfirmedReady = keys,
        bumpInvalidationEpoch = true,
    )
}

/** Marks every key alias for [account] as requiring recovery and withdraws confirmed-ready status. */
internal fun AccountSetupCoordinator.markRecoveryRequiredForAccount(account: String) {
    val keys = accountKeys(account)
    updateEligibility(
        nextPending = { it - keys },
        nextRecoveryRequired = { it + keys },
        nextReadFailed = { it - keys },
        invalidateConfirmedReady = keys,
        bumpInvalidationEpoch = true,
    )
}

/** Marks every key alias for [account] ready and invalidates backup scheduling if Compose-visible sets changed. */
internal fun AccountSetupCoordinator.markReadyForAccount(
    account: String,
    runtimeGeneration: Int? = null,
    runtime: MarmotInterface? = null,
    expectedEpoch: Long? = null,
) {
    val keys = accountKeys(account)
    if (eligibilityState.markReady(keys, runtimeGeneration, runtime, expectedEpoch)) {
        HistoryBackupScheduleSignals.invalidate()
    }
}
