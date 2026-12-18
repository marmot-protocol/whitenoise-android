package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.withContext

/** Result of one off-main credential probe across both device-credential and White Noise passcode modes. */
internal data class EffectiveCredentialProbeResult(
    val availability: AppLockCredentialAvailability,
    val deviceAvailable: Boolean,
    val passcodeStatus: PasscodeStoreStatus?,
)

/** Combines a device-credential probe with passcode store status when passcode mode is active. */
internal suspend fun AppLockController.resolveProbedAvailability(deviceAvailability: AppLockCredentialAvailability): EffectiveCredentialProbeResult {
    val deviceAvailable = deviceAvailability != AppLockCredentialAvailability.ConfirmedUnavailable
    if (!usesPasscodeCover) {
        return EffectiveCredentialProbeResult(deviceAvailability, deviceAvailable, passcodeStatus = null)
    }
    return EffectiveCredentialProbeResult(
        availability = AppLockCredentialAvailability.Available,
        deviceAvailable = deviceAvailable,
        passcodeStatus = passcode.readStatusOffMain(),
    )
}

/** Applies off-main device and passcode probe metadata on Main without interrupting the active decision. */
internal fun AppLockController.applyEffectiveProbeMetadata(result: EffectiveCredentialProbeResult) {
    updateLastDeviceCredentialAvailable(result.deviceAvailable)
    result.passcodeStatus?.let(passcode::applyReadStatus)
}

/**
 * Transactionally enables or switches App Lock to White Noise passcode mode, cancelling any outstanding
 * device-credential probe and recording a fresh unlock baseline once committed.
 */
internal suspend fun AppLockController.enablePasscodeLock(
    raw: String,
    kind: AppLockPasscodeKind,
): Boolean {
    cancelActiveProbe()
    return passcode.enablePasscode(raw, kind) {
        commitPasscodePolicyState(newRequired = true, recordFreshBaseline = true, clearCover = false)
    }
}

/** Replaces the persisted White Noise passcode verifier after current-passcode verification. */
internal suspend fun AppLockController.changePasscodeLock(
    newRaw: String,
    newKind: AppLockPasscodeKind,
): Boolean = passcode.changePasscode(newRaw, newKind)

/**
 * Switches App Lock from White Noise passcode to Device screen lock after current-passcode verification.
 * Refuses to switch if Android no longer confirms a device screen lock.
 */
internal suspend fun AppLockController.switchToDeviceCredentialLock(): Boolean {
    val credentialGeneration = passcode.credentialGeneration.get()
    val foregroundGeneration = foregroundAccessGeneration
    val availability = withContext(persistenceDispatcher) { probeDeviceCredentialAvailability() }
    val available = availability == AppLockCredentialAvailability.Available
    updateLastDeviceCredentialAvailable(availability != AppLockCredentialAvailability.ConfirmedUnavailable)
    if (!available ||
        !foregroundWorkAllowed ||
        foregroundGeneration != foregroundAccessGeneration ||
        credentialGeneration != passcode.credentialGeneration.get()
    ) {
        return false
    }
    cancelActiveProbe()
    return passcode.switchToDeviceCredential {
        commitPasscodePolicyState(newRequired = true, recordFreshBaseline = true, clearCover = false)
    }
}

/**
 * Disables App Lock cleanly. In passcode mode this commits `require_app_unlock=false` before deleting the
 * persisted verifier and biometric shortcut key.
 */
internal suspend fun AppLockController.disableAppLock(): Boolean {
    cancelActiveProbe()
    if (!passcode.usesPasscodeCover) {
        updateRequired(false)
        return true
    }
    return passcode.disableLock {
        commitPasscodePolicyState(newRequired = false, recordFreshBaseline = false, clearCover = true)
    }
}

/**
 * Verifies a lock-screen passcode submission off-main, rejecting stale completions if the app backgrounded,
 * switched methods, or replaced its passcode while verification was in flight.
 */
internal suspend fun AppLockController.submitPasscodeUnlock(
    candidate: String,
    dismissRetainedVisibleConversation: Boolean = true,
): PasscodeVerifyOutcome {
    if (!canCommitPasscodeUnlock()) return PasscodeVerifyOutcome.StorageUnavailable
    val generation = passcode.credentialGeneration.get()
    val foregroundGeneration = foregroundAccessGeneration
    val outcome = passcode.verifyPasscode(candidate)
    if (!canCommitPasscodeUnlock() ||
        passcode.credentialGeneration.get() != generation ||
        foregroundAccessGeneration != foregroundGeneration
    ) {
        return outcome
    }
    when (outcome) {
        PasscodeVerifyOutcome.Verified -> {
            sessions.clear()
            markUnlockSucceeded(dismissRetainedVisibleConversation = dismissRetainedVisibleConversation)
        }
        is PasscodeVerifyOutcome.Incorrect -> {
            if (outcome.lockoutRemainingMillis == 0L) {
                markUnlockFailed(AppText.Resource(R.string.app_lock_passcode_incorrect))
            } else {
                clearUnlockError()
            }
        }
        is PasscodeVerifyOutcome.LockedOut -> clearUnlockError()
        PasscodeVerifyOutcome.StorageUnavailable,
        PasscodeVerifyOutcome.NotConfigured,
        -> {
            markUnlockFailed(AppText.Resource(R.string.app_lock_passcode_storage_unavailable))
        }
    }
    return outcome
}

/** Starts a fresh unlock session for a user-initiated biometric shortcut tap on the passcode lock screen. */
internal fun AppLockController.requestBiometricShortcutUnlock() {
    if (!screenVisible || !usesPasscodeCover || evaluationPending) return
    sessions.clear()
    if (sessions.begin()) {
        passcode.explicitBiometricPromptSessionId = sessions.activeSessionId
        clearUnlockError()
    }
}

/** Formats remaining lockout milliseconds as `M:SS` (ceiling-rounded to seconds, minimum `0:01`). */
internal fun formatPasscodeLockoutDuration(remainingMillis: Long): String {
    val totalSeconds = ((remainingMillis.coerceAtLeast(1L) + 999L) / 1_000L).coerceAtLeast(1L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}
