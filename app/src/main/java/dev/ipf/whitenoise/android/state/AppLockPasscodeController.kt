package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.PasscodeBiometricCryptoGate
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns White Noise passcode method state, transactional method switches, and serialized verification.
 *
 * Kept separate from [AppLockController] so passcode storage, throttle state, and generation ownership stay
 * modular while sharing the exact same lock cover, grace baseline, and audio/notification admission rules.
 */
@Suppress("TooManyFunctions") // Single cohesive owner for passcode state and atomic policy transitions.
internal class AppLockPasscodeController(
    private val preferences: SharedPreferences,
    private val scope: CoroutineScope,
    private val persistenceDispatcher: CoroutineDispatcher,
    private val owner: AppLockPasscodeOwner,
    private val initialRequired: Boolean,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val onPolicyUncertain: () -> Unit = {},
    private val onVerificationStorageUnavailable: () -> Unit = {},
    private val deleteBiometricKey: () -> Unit = { PasscodeBiometricCryptoGate().deleteKey() },
) {
    private val policyMutation = Mutex()
    private val biometricKeyMutex = Mutex()

    /** Serialize operations on the shared biometric alias off Main, including a cancelled enrollment. */
    suspend fun <T> withBiometricKey(operation: () -> T): T =
        withContext(persistenceDispatcher) {
            biometricKeyMutex.withLock { operation() }
        }

    private var policyUnavailable = false

    var method by mutableStateOf(
        runCatching {
            AppLockMethod.fromPreference(preferences.getString(APP_LOCK_METHOD_KEY, null), initialRequired)
        }.getOrDefault(if (initialRequired) AppLockMethod.Corrupt else AppLockMethod.DeviceCredential),
    )
        private set

    var biometricEnabled by mutableStateOf(
        runCatching { preferences.getBoolean(APP_LOCK_PASSCODE_BIOMETRIC_KEY, false) }.getOrDefault(false),
    )
        private set

    var kind by mutableStateOf(AppLockPasscodeKind.Pin)
        private set

    var lockoutRemainingMillis by mutableLongStateOf(0L)
        private set

    var lockoutAnchorElapsedRealtime by mutableLongStateOf(0L)
        private set

    var biometricInvalidated by mutableStateOf(false)
        private set

    var storageUnavailable by mutableStateOf(method == AppLockMethod.Corrupt)
        private set

    var verifying by mutableStateOf(false)
        private set

    /** Session id for which the optional biometric shortcut already auto-prompted, preventing cancel loops. */
    var autoBiometricPromptedSessionId: Long? = null

    /** Session id for which the user explicitly tapped "Use biometrics" on the passcode lock screen. */
    var explicitBiometricPromptSessionId: Long? = null

    /** Bumped on every method switch, passcode change, or disable so stale async results are rejected. */
    val credentialGeneration = AtomicLong(0L)

    /** True whenever App Lock must fail closed through the passcode cover rather than Android device auth. */
    val usesPasscodeCover: Boolean
        get() = method == AppLockMethod.Passcode || method == AppLockMethod.Corrupt

    /** True when the biometric shortcut may be offered on the lock screen or sensitive-action prompt. */
    fun canOfferBiometricShortcut(strongBiometricAvailable: Boolean): Boolean =
        method == AppLockMethod.Passcode &&
            biometricEnabled &&
            !biometricInvalidated &&
            !storageUnavailable &&
            !policyMutation.isLocked &&
            !verifying &&
            currentLockoutRemainingMillis() == 0L &&
            strongBiometricAvailable

    /** True when [MainActivity] should launch the biometric-only prompt for [sessionId] in passcode mode. */
    fun shouldLaunchBiometricPrompt(
        sessionId: Long,
        strongBiometricAvailable: Boolean,
    ): Boolean {
        if (!canOfferBiometricShortcut(strongBiometricAvailable)) return false
        val explicit = explicitBiometricPromptSessionId == sessionId
        if (explicit) explicitBiometricPromptSessionId = null
        val launch = explicit || autoBiometricPromptedSessionId != sessionId
        if (launch) autoBiometricPromptedSessionId = sessionId
        return launch
    }

    /** Computes live remaining lockout milliseconds without hitting storage on every countdown tick. */
    fun currentLockoutRemainingMillis(nowElapsedRealtime: Long = elapsedRealtime()): Long {
        val base = lockoutRemainingMillis
        if (base <= 0L) return 0L
        val elapsed = (nowElapsedRealtime - lockoutAnchorElapsedRealtime).coerceAtLeast(0L)
        return (base - elapsed).coerceAtLeast(0L)
    }

    /** Reads status off-main without touching Compose snapshot state. */
    suspend fun readStatusOffMain(): PasscodeStoreStatus =
        if (method == AppLockMethod.Corrupt || policyUnavailable) {
            PasscodeStoreStatus.StorageUnavailable
        } else {
            owner.readStatus()
        }

    /** Applies a status snapshot previously read off-main onto Compose state on Main. */
    fun applyReadStatus(status: PasscodeStoreStatus) {
        if (method == AppLockMethod.Corrupt || policyUnavailable) {
            storageUnavailable = true
            return
        }
        applyStatus(status)
    }

    /** Refreshes passcode metadata and lockout state from the dedicated encrypted store. */
    suspend fun refreshStatus() {
        val generation = credentialGeneration.get()
        val status = readStatusOffMain()
        if (generation != credentialGeneration.get()) return
        applyReadStatus(status)
        if (storageUnavailable) onVerificationStorageUnavailable()
    }

    /**
     * Transactionally enables or switches App Lock to White Noise passcode mode:
     * 1. Persists the salted, Keystore-HMAC-bound verifier durably first.
     * 2. Commits `require_app_unlock=true`, `app_lock_method=passcode`, `app_lock_passcode_biometric=false`
     *    synchronously in one `SharedPreferences.Editor.commit()`.
     * If persistence fails, keep the verifier until the policy has been reconciled.
     */
    suspend fun enablePasscode(
        raw: String,
        passcodeKind: AppLockPasscodeKind,
        onCommitted: () -> Unit,
    ): Boolean =
        mutatePolicy {
            if (usesPasscodeCover) return@mutatePolicy false
            val savedVerifier = owner.saveNewPasscode(raw, passcodeKind)
            if (!savedVerifier) return@mutatePolicy false
            val committed =
                commitPolicySync(
                    required = true,
                    newMethod = AppLockMethod.Passcode,
                    newBiometricEnabled = false,
                )
            if (!committed) return@mutatePolicy false
            credentialGeneration.incrementAndGet()
            method = AppLockMethod.Passcode
            biometricEnabled = false
            kind = passcodeKind
            lockoutRemainingMillis = 0L
            lockoutAnchorElapsedRealtime = 0L
            biometricInvalidated = false
            storageUnavailable = false
            autoBiometricPromptedSessionId = null
            onCommitted()
            withBiometricKey(deleteBiometricKey)
            true
        }

    /** Replaces the persisted verifier after the caller has verified the current passcode. */
    suspend fun changePasscode(
        newRaw: String,
        newKind: AppLockPasscodeKind,
    ): Boolean =
        mutatePolicy {
            if (method != AppLockMethod.Passcode) return@mutatePolicy false
            val saved = owner.saveNewPasscode(newRaw, newKind)
            if (!saved) return@mutatePolicy false
            credentialGeneration.incrementAndGet()
            kind = newKind
            lockoutRemainingMillis = 0L
            lockoutAnchorElapsedRealtime = 0L
            biometricInvalidated = false
            storageUnavailable = false
            true
        }

    /**
     * Switches from White Noise passcode to Device screen lock after current passcode verification.
     * Commits the policy switch durably first, then cleans up the obsolete passcode store and biometric key.
     */
    suspend fun switchToDeviceCredential(onCommitted: () -> Unit): Boolean =
        mutatePolicy {
            if (method != AppLockMethod.Passcode) return@mutatePolicy false
            val committed =
                commitPolicySync(
                    required = true,
                    newMethod = AppLockMethod.DeviceCredential,
                    newBiometricEnabled = false,
                )
            if (!committed) return@mutatePolicy false
            credentialGeneration.incrementAndGet()
            method = AppLockMethod.DeviceCredential
            biometricEnabled = false
            biometricInvalidated = false
            lockoutRemainingMillis = 0L
            lockoutAnchorElapsedRealtime = 0L
            storageUnavailable = false
            autoBiometricPromptedSessionId = null
            onCommitted()
            owner.clearPasscodeData()
            withBiometricKey(deleteBiometricKey)
            true
        }

    /**
     * Disables App Lock cleanly and removes any persisted passcode verifier and biometric shortcut key.
     * Commits `require_app_unlock=false` first so a crash never leaves an enabled lock without a verifier.
     */
    suspend fun disableLock(onCommitted: () -> Unit): Boolean =
        mutatePolicy {
            if (method != AppLockMethod.Passcode) return@mutatePolicy false
            val committed =
                commitPolicySync(
                    required = false,
                    newMethod = AppLockMethod.DeviceCredential,
                    newBiometricEnabled = false,
                )
            if (!committed) return@mutatePolicy false
            credentialGeneration.incrementAndGet()
            method = AppLockMethod.DeviceCredential
            biometricEnabled = false
            biometricInvalidated = false
            lockoutRemainingMillis = 0L
            lockoutAnchorElapsedRealtime = 0L
            storageUnavailable = false
            autoBiometricPromptedSessionId = null
            onCommitted()
            owner.clearPasscodeData()
            withBiometricKey(deleteBiometricKey)
            true
        }

    /** Enables or disables the optional biometric shortcut durably. */
    suspend fun updateBiometricEnabled(enabled: Boolean): Boolean =
        mutatePolicy {
            if (method != AppLockMethod.Passcode) return@mutatePolicy false
            if (enabled && !owner.clearBiometricInvalidated()) return@mutatePolicy false
            val committed =
                commitPolicySync(
                    required = true,
                    newMethod = AppLockMethod.Passcode,
                    newBiometricEnabled = enabled,
                )
            if (!committed) return@mutatePolicy false
            credentialGeneration.incrementAndGet()
            biometricEnabled = enabled
            if (enabled) {
                biometricInvalidated = false
            } else {
                withBiometricKey(deleteBiometricKey)
            }
            true
        }

    /** Disables an invalidated shortcut immediately and checks ownership before updating its policy. */
    fun handleBiometricInvalidated(onError: (AppText) -> Unit) {
        if (method != AppLockMethod.Passcode || !biometricEnabled) return
        biometricEnabled = false
        biometricInvalidated = true
        // The typed passcode still belongs to the active challenge. Only the shortcut is revoked.
        val generation = credentialGeneration.get()
        onError(AppText.Resource(R.string.app_lock_biometric_invalidated))
        scope.launch {
            mutatePolicy {
                if (method != AppLockMethod.Passcode || credentialGeneration.get() != generation) {
                    return@mutatePolicy false
                }
                val saved = owner.markBiometricInvalidated()
                val committed =
                    commitPolicySync(
                        required = true,
                        newMethod = AppLockMethod.Passcode,
                        newBiometricEnabled = false,
                    )
                committed && saved
            }
        }
    }

    /** Rechecks durable verifier readiness and lockout before accepting a biometric success. */
    suspend fun permitsBiometricSuccess(generation: Long): Boolean {
        if (!ownsBiometricRequest(generation)) return false
        val status = readStatusOffMain()
        return if (ownsBiometricRequest(generation)) {
            applyReadStatus(status)
            if (storageUnavailable) onVerificationStorageUnavailable()
            status is PasscodeStoreStatus.Ready &&
                !status.biometricInvalidated &&
                status.lockoutRemainingMillis == 0L &&
                ownsBiometricRequest(generation)
        } else {
            false
        }
    }

    /** Rejects a callback if a policy edit or a concurrent passcode attempt took ownership. */
    private fun ownsBiometricRequest(generation: Long): Boolean =
        biometricEnabled && !biometricInvalidated && credentialGeneration.get() == generation && canVerifyPasscode()

    /** All challenges must share one available verifier and one in-flight attempt. */
    private fun canVerifyPasscode(): Boolean {
        val configured = method == AppLockMethod.Passcode && !policyUnavailable
        return configured && !policyMutation.isLocked && !verifying
    }

    /** Serialized verification entry point shared by AppLockScreen and all sensitive-action challenges. */
    suspend fun verifyPasscode(candidate: String): PasscodeVerifyOutcome {
        if (!canVerifyPasscode()) {
            return PasscodeVerifyOutcome.StorageUnavailable
        }
        verifying = true
        return try {
            val outcome = owner.verifyAttempt(candidate)
            when (outcome) {
                PasscodeVerifyOutcome.Verified -> {
                    lockoutRemainingMillis = 0L
                    lockoutAnchorElapsedRealtime = 0L
                    storageUnavailable = false
                }
                is PasscodeVerifyOutcome.Incorrect -> {
                    updateLockout(outcome.lockoutRemainingMillis)
                    storageUnavailable = false
                }
                is PasscodeVerifyOutcome.LockedOut -> {
                    updateLockout(outcome.remainingMillis)
                    storageUnavailable = false
                }
                PasscodeVerifyOutcome.StorageUnavailable,
                PasscodeVerifyOutcome.NotConfigured,
                -> {
                    storageUnavailable = true
                    onVerificationStorageUnavailable()
                }
            }
            outcome
        } finally {
            verifying = false
        }
    }

    /** Checkpoints an active lockout countdown when backgrounding. */
    fun checkpointOnBackground() {
        if (method != AppLockMethod.Passcode || lockoutRemainingMillis <= 0L) return
        scope.launch { owner.checkpointLockoutOnBackground() }
    }

    /** Resets transient unlock-session tracking after a successful unlock. */
    fun onUnlockSucceeded() {
        autoBiometricPromptedSessionId = null
        explicitBiometricPromptSessionId = null
    }

    /** Treat an absent verifier as unavailable while passcode mode is selected. */
    private fun applyStatus(status: PasscodeStoreStatus) {
        when (status) {
            is PasscodeStoreStatus.Ready -> {
                kind = status.kind
                biometricInvalidated = status.biometricInvalidated
                storageUnavailable = false
                updateLockout(status.lockoutRemainingMillis)
            }
            PasscodeStoreStatus.Unconfigured,
            PasscodeStoreStatus.StorageUnavailable,
            -> {
                storageUnavailable = true
            }
        }
    }

    /** Anchor the displayed wait to elapsed time without writing on every tick. */
    private fun updateLockout(remainingMillis: Long) {
        lockoutRemainingMillis = remainingMillis.coerceAtLeast(0L)
        lockoutAnchorElapsedRealtime = if (remainingMillis > 0L) elapsedRealtime() else 0L
    }

    /** Completes any started write even if the screen or the Android host disappears. */
    private suspend fun mutatePolicy(change: suspend () -> Boolean): Boolean {
        if (verifying || policyUnavailable || !policyMutation.tryLock()) return false
        return try {
            withContext(NonCancellable) { change() }
        } finally {
            policyMutation.unlock()
        }
    }

    /** Restore the previous snapshot on a failed commit and cover the app if restoration fails. */
    private suspend fun commitPolicySync(
        required: Boolean,
        newMethod: AppLockMethod,
        newBiometricEnabled: Boolean,
    ): Boolean {
        val result =
            withContext(persistenceDispatcher) {
                val previous = runCatching { preferences.all }.getOrNull() ?: return@withContext false to false
                val saved = writePolicy(required, newMethod.preferenceValue, newBiometricEnabled)
                if (saved) return@withContext true to true
                // A failed commit can update the in-process snapshot. Restore the last known values.
                val restored =
                    writePolicy(
                        previous[AppLockController.REQUIRE_APP_UNLOCK_KEY] as? Boolean ?: false,
                        previous[APP_LOCK_METHOD_KEY] as? String,
                        previous[APP_LOCK_PASSCODE_BIOMETRIC_KEY] as? Boolean ?: false,
                    )
                false to restored
            }
        if (!result.second) {
            policyUnavailable = true
            method = AppLockMethod.Corrupt
            storageUnavailable = true
            credentialGeneration.incrementAndGet()
            onPolicyUncertain()
        }
        return result.first
    }

    /** Commit all three admission settings through one editor before signaling success. */
    private fun writePolicy(
        required: Boolean,
        method: String?,
        biometricEnabled: Boolean,
    ): Boolean =
        runCatching {
            preferences
                .edit()
                .putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, required)
                .putString(APP_LOCK_METHOD_KEY, method)
                .putBoolean(APP_LOCK_PASSCODE_BIOMETRIC_KEY, biometricEnabled)
                .commit()
        }.getOrDefault(false)

    companion object {
        const val APP_LOCK_METHOD_KEY = "app_lock_method"
        const val APP_LOCK_PASSCODE_BIOMETRIC_KEY = "app_lock_passcode_biometric"
    }
}
