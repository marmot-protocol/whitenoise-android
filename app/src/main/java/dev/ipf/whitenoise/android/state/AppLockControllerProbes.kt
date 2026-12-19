package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pre-warms the unlock baseline off-main and preserves any newer baseline recorded during the read. */
internal fun AppLockController.prewarmUnlockTimestamp() {
    if (!required) return
    lockScope.launch {
        val warmed = withContext(Dispatchers.IO) { AppLockPreferences.readUnlockBaseline(lockContext) }
        prewarmBaselineIfUnset(warmed)
    }
}

/** Invalidates the current probe generation and cancels any in-flight credential probe. */
internal fun AppLockController.cancelActiveProbe() {
    probeGeneration.incrementAndGet()
    activeProbeJob.getAndSet(null)?.cancel()
}

/** Installs [job] as the active probe only if [generation] is still the newest probe generation. */
internal fun AppLockController.replaceActiveProbe(
    job: Job,
    generation: Long,
) {
    while (true) {
        val previous = activeProbeJob.get()
        if (generation != probeGeneration.get()) {
            job.cancel()
            return
        }
        if (activeProbeJob.compareAndSet(previous, job)) {
            previous?.cancel()
            return
        }
    }
}

/** Runs one off-main credential probe and drops stale results before applying metadata on Main. */
internal fun AppLockController.launchCredentialProbe(onResult: (AppLockCredentialAvailability) -> Unit) {
    launchCredentialProbe(loadBaseline = null) { availability, _ -> onResult(availability) }
}

/** Checks credentials and reads the saved grace baseline under the same probe generation. */
internal fun AppLockController.launchCredentialProbeWithBaseline(
    cachedBaseline: AppLockBaseline?,
    onResult: (AppLockCredentialAvailability, AppLockBaseline?) -> Unit,
) {
    launchCredentialProbe(
        loadBaseline = { cachedBaseline ?: AppLockPreferences.readUnlockBaseline(lockContext) },
        onResult = onResult,
    )
}

/** Binds the credential and optional baseline to the same generation before making an admission decision. */
private fun AppLockController.launchCredentialProbe(
    loadBaseline: (() -> AppLockBaseline?)?,
    onResult: (AppLockCredentialAvailability, AppLockBaseline?) -> Unit,
) {
    val generation = probeGeneration.incrementAndGet()
    val job =
        lockScope.launch {
            while (generation == probeGeneration.get()) {
                val credentialGeneration = passcode.credentialGeneration.get()
                val (probed, baseline) =
                    withContext(persistenceDispatcher) {
                        val result = resolveProbedAvailability(probeDeviceCredentialAvailability())
                        val baseline =
                            if (result.availability != AppLockCredentialAvailability.ConfirmedUnavailable) {
                                loadBaseline?.invoke()
                            } else {
                                null
                            }
                        result to baseline
                    }
                if (generation != probeGeneration.get()) return@launch
                if (credentialGeneration != passcode.credentialGeneration.get()) continue
                applyEffectiveProbeMetadata(probed)
                if (usesPasscodeCover && passcode.storageUnavailable) {
                    coverUnavailablePasscode()
                } else {
                    onResult(probed.availability, baseline)
                }
                return@launch
            }
        }
    replaceActiveProbe(job, generation)
}

/** Combines a device-credential probe with passcode store status when passcode mode is active. */
internal suspend fun AppLockController.resolveProbedAvailability(device: AppLockCredentialAvailability): LockProbe {
    val deviceAvailable = device != AppLockCredentialAvailability.ConfirmedUnavailable
    if (!usesPasscodeCover) {
        return LockProbe(device, deviceAvailable, passcodeStatus = null)
    }
    return LockProbe(
        availability = AppLockCredentialAvailability.Available,
        deviceAvailable = deviceAvailable,
        passcodeStatus = passcode.readStatusOffMain(),
    )
}

/** Applies off-main device and passcode probe metadata on Main without interrupting the active decision. */
internal fun AppLockController.applyEffectiveProbeMetadata(result: LockProbe) {
    updateLastDeviceCredentialAvailable(result.deviceAvailable)
    result.passcodeStatus?.let(passcode::applyReadStatus)
}
