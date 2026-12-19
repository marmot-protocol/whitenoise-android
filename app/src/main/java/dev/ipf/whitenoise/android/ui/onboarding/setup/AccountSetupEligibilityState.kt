package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.HistoryBackupScheduleSignals
import java.lang.ref.WeakReference

/** Holds Compose-backed setup eligibility sets and invalidates backup scheduling on every state transition. */
internal class AccountSetupEligibilityState {
    private var pending by mutableStateOf(emptySet<String>())
    private var recoveryRequired by mutableStateOf(emptySet<String>())
    private var readFailed by mutableStateOf(emptySet<String>())
    private var confirmedReady = emptySet<String>()
    private var confirmedReadyEpoch = -1
    private var confirmedReadyRuntime: WeakReference<MarmotInterface>? = null

    /** Whether [account] requires explicit destructive recovery before resuming setup. */
    fun needsRecovery(account: String): Boolean = synchronized(this) { account in recoveryRequired }

    /** Whether [account] is eligible for ordinary background and switcher surfaces. */
    fun eligible(account: AccountSummaryFfi): Boolean =
        synchronized(this) {
            account.label !in pending && account.label !in recoveryRequired
        }

    /** Whether the last setup check for [account] failed transiently and must be reread. */
    fun isReadFailed(account: String): Boolean = synchronized(this) { account in readFailed }

    /**
     * Whether [account] was already confirmed ready for the exact [runtimeGeneration] and [runtime] instance,
     * with no pending setup, recovery requirement, or read failure.
     */
    fun isConfirmedReady(
        account: String,
        runtimeGeneration: Int,
        runtime: MarmotInterface,
    ): Boolean =
        synchronized(this) {
            confirmedReadyEpoch == runtimeGeneration &&
                confirmedReadyRuntime?.get() === runtime &&
                account in confirmedReady &&
                account !in pending &&
                account !in recoveryRequired &&
                account !in readFailed
        }

    /** Removes [account] from the confirmed-ready fast path so the next route reads MDK directly. */
    fun invalidateReady(account: String) {
        synchronized(this) { confirmedReady = confirmedReady - account }
    }

    /** Returns three-valued backup scheduling eligibility: null triggers a reread after a transient failure. */
    fun backupScheduleEligibility(account: AccountSummaryFfi): Boolean? =
        synchronized(this) {
            when {
                account.label in readFailed -> null
                account.label in pending || account.label in recoveryRequired -> false
                else -> true
            }
        }

    /** Records a transient read failure and withdraws any confirmed-ready fast-path entry for [account]. */
    fun markReadFailed(account: String) {
        updateEligibility(
            nextPending = { it + account },
            nextReadFailed = { it + account },
            invalidateConfirmedReady = account,
        )
    }

    /** Marks [account] as requiring explicit recovery and withdraws confirmed-ready fast-path status. */
    fun markRecoveryRequired(account: String) {
        updateEligibility(
            nextPending = { it - account },
            nextRecoveryRequired = { it + account },
            nextReadFailed = { it - account },
            invalidateConfirmedReady = account,
        )
    }

    /** Marks [account] as having unfinished setup and withdraws confirmed-ready fast-path status. */
    fun markPending(account: String) {
        updateEligibility(
            nextPending = { it + account },
            nextReadFailed = { it - account },
            invalidateConfirmedReady = account,
        )
    }

    /** Marks [account] ready and optionally caches confirmed-ready status for [runtimeGeneration] and [runtime]. */
    fun markReady(
        account: String,
        runtimeGeneration: Int? = null,
        runtime: MarmotInterface? = null,
    ) {
        val changed =
            synchronized(this) {
                if (runtimeGeneration != null && runtime != null) {
                    if (confirmedReadyEpoch != runtimeGeneration || confirmedReadyRuntime?.get() !== runtime) {
                        confirmedReadyEpoch = runtimeGeneration
                        confirmedReadyRuntime = WeakReference(runtime)
                        confirmedReady = setOf(account)
                    } else {
                        confirmedReady = confirmedReady + account
                    }
                }
                val updatedPending = pending - account
                val updatedFailed = readFailed - account
                val diff = pending != updatedPending || readFailed != updatedFailed
                pending = updatedPending
                readFailed = updatedFailed
                diff
            }
        if (changed) HistoryBackupScheduleSignals.invalidate()
    }

    /** Replaces eligibility sets atomically and optionally seeds confirmed-ready accounts for a runtime. */
    @Suppress("LongParameterList") // Atomic update keeps eligibility sets and confirmed-ready epoch consistent.
    fun updateEligibility(
        nextPending: (Set<String>) -> Set<String> = { it },
        nextRecoveryRequired: (Set<String>) -> Set<String> = { it },
        nextReadFailed: (Set<String>) -> Set<String> = { it },
        confirmedReady: Set<String>? = null,
        confirmedRuntimeGeneration: Int? = null,
        confirmedRuntime: MarmotInterface? = null,
        invalidateConfirmedReady: String? = null,
    ) {
        val changed =
            synchronized(this) {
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
                if (invalidateConfirmedReady != null) {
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
        if (changed) HistoryBackupScheduleSignals.invalidate()
    }
}
