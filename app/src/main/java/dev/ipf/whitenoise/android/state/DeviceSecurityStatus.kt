package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Interprets MDK's [DeviceSecurityStatusFfi] for quantum-safe readiness without recreating protocol policy.
 * Only operated post-quantum ciphersuites (currently `0x0020`, excluding retired suites) qualify as ready,
 * and the slot must be published with a non-empty account quantum-safe key hash.
 */
internal object QuantumSafeReadiness {
    const val CLASSICAL_CIPHERSUITE: UShort = 0x0001u
    const val QUANTUM_SAFE_CIPHERSUITE: UShort = 0x0020u

    val operatedPostQuantumCiphersuites: Set<UShort> = setOf(QUANTUM_SAFE_CIPHERSUITE)

    /** True only for currently operated quantum-safe ciphersuites. */
    fun isOperatedQuantumSafe(ciphersuite: UShort): Boolean = ciphersuite in operatedPostQuantumCiphersuites

    /** True when this device has a published operated quantum-safe slot backed by an account PQ key. */
    fun isReady(status: DeviceSecurityStatusFfi?): Boolean =
        status?.keyPackageSlots?.any { slot ->
            isOperatedQuantumSafe(slot.ciphersuite) &&
                slot.published &&
                !slot.accountPqKeyHashHex.isNullOrBlank()
        } == true
}

/**
 * In-process signal raised after a confirmed local key-package mutation so Settings readiness indicators
 * refresh without waiting for an external relay notification.
 */
internal object DeviceSecuritySignals {
    private val mutableRevision = MutableStateFlow(0L)

    /** Monotonic counter incremented when a local key-package mutation succeeds. */
    val revision: StateFlow<Long> = mutableRevision.asStateFlow()

    /** Notifies listeners that key-package slot readiness should be re-read from MDK. */
    fun notifyChanged() {
        mutableRevision.update { it + 1L }
    }
}

/** True when [this] native event can change [accountRef]'s device security or key-package readiness. */
internal fun MarmotEventFfi.affectsDeviceSecurityStatus(accountRef: String): Boolean =
    when (this) {
        is MarmotEventFfi.LinkedDevicesChanged -> accountLabel == accountRef
        is MarmotEventFfi.KeyPackageRefreshOverdueChanged -> accountLabel == accountRef
        else -> false
    }

/**
 * Reads MDK's authoritative [DeviceSecurityStatusFfi] off the main thread for [account] (or the active
 * account), dropping late results after an account switch or runtime replacement.
 */
internal suspend fun WhiteNoiseAppState.fetchDeviceSecurityStatus(account: String? = null): DeviceSecurityStatusFfi? =
    runCatchingCancellable { fetchDeviceSecurityStatusOrThrow(account) }.getOrNull()

/**
 * Reads MDK's authoritative [DeviceSecurityStatusFfi] off the main thread for [account], propagating native
 * failures so callers that need partial-refresh error handling can distinguish failure from ownership loss.
 */
internal suspend fun WhiteNoiseAppState.fetchDeviceSecurityStatusOrThrow(account: String?): DeviceSecurityStatusFfi? =
    captureKeyPackageOwner(account)?.let { owner ->
        marmotIo { deviceSecurityStatus(owner.account) }
            .takeIf { isCurrentKeyPackageOwner(owner) }
    }
