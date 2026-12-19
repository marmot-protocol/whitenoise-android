package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Snapshot of the persisted passcode verifier and throttle state. */
internal sealed interface PasscodeStoreStatus {
    data object Unconfigured : PasscodeStoreStatus

    data class Ready(
        val kind: AppLockPasscodeKind,
        val failedAttempts: Int,
        val lockoutRemainingMillis: Long,
        val biometricInvalidated: Boolean,
    ) : PasscodeStoreStatus

    data object StorageUnavailable : PasscodeStoreStatus
}

/** Terminal outcome of a serialized passcode verification attempt. */
internal sealed interface PasscodeVerifyOutcome {
    data object Verified : PasscodeVerifyOutcome

    data class Incorrect(
        val failedAttempts: Int,
        val lockoutRemainingMillis: Long,
    ) : PasscodeVerifyOutcome

    data class LockedOut(
        val remainingMillis: Long,
    ) : PasscodeVerifyOutcome

    data object StorageUnavailable : PasscodeVerifyOutcome

    data object NotConfigured : PasscodeVerifyOutcome
}

private data class PasscodeStoredRecord(
    val verifier: AppLockPasscodeVerifierRecord,
    val throttle: AppLockPasscodeThrottleState,
    val biometricInvalidated: Boolean,
)

/**
 * Single serialized owner of the White Noise passcode verifier and durable attempt throttle.
 *
 * Uses a dedicated [KeystoreSecureStore] separate from [AppLockPreferences]'s grace-baseline store,
 * with rollback-on-failed-commit and NO auto-clear on read failure so Keystore faults fail closed.
 * Every verification attempt durably reserves its incremented failure state BEFORE running PBKDF2,
 * ensuring cancellation or process death cannot refund an attempt.
 */
@Suppress("TooManyFunctions") // Single serialized persistence boundary for passcode lifecycle operations.
internal class AppLockPasscodeOwner(
    private val store: KeystoreSecureStore,
    private val hmacProvider: PasscodeHmacProvider,
    private val crypto: AppLockPasscodeCrypto = AppLockPasscodeCrypto(hmacProvider),
    private val throttle: AppLockPasscodeThrottle = AppLockPasscodeThrottle(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val bootCount: () -> Int?,
) {
    private val mutex = Mutex()

    /** Reads the current passcode store status, re-anchoring across reboots if needed. */
    suspend fun readStatus(): PasscodeStoreStatus =
        withContext(ioDispatcher) {
            mutex.withLock {
                when (val loaded = readRecord()) {
                    is ReadResult.Empty -> PasscodeStoreStatus.Unconfigured
                    is ReadResult.Error -> PasscodeStoreStatus.StorageUnavailable
                    is ReadResult.Ok -> {
                        val now = elapsedRealtime()
                        val boot = bootCount()
                        val eval = throttle.evaluate(loaded.record.throttle, now, boot)
                        if (eval.needsReanchorPersistence) {
                            if (!persistThrottle(loaded.record.copy(throttle = eval.reanchoredState))) {
                                return@withLock PasscodeStoreStatus.StorageUnavailable
                            }
                        }
                        PasscodeStoreStatus.Ready(
                            kind = loaded.record.verifier.kind,
                            failedAttempts = loaded.record.throttle.failedAttempts,
                            lockoutRemainingMillis = eval.remainingMillis,
                            biometricInvalidated = loaded.record.biometricInvalidated,
                        )
                    }
                }
            }
        }

    /** Creates and durably commits a new salted, device-bound verifier; resets throttle state. */
    suspend fun saveNewPasscode(
        raw: String,
        kind: AppLockPasscodeKind,
    ): Boolean =
        withContext(ioDispatcher) {
            mutex.withLock {
                val verifier = runCatching { crypto.createVerifier(raw, kind) }.getOrNull() ?: return@withLock false
                val record =
                    PasscodeStoredRecord(
                        verifier = verifier,
                        throttle = AppLockPasscodeThrottleState(),
                        biometricInvalidated = false,
                    )
                val saved = persistRecord(record)
                if (saved) throttle.clearProcessFallbackAnchor()
                saved
            }
        }

    /**
     * Serialized, fail-closed verification shared by App Lock and every sensitive-action challenge.
     *
     * Durably reserves the incremented attempt and lockout wait BEFORE running PBKDF2, and resets
     * durably only after a constant-time MAC match.
     */
    suspend fun verifyAttempt(candidate: String): PasscodeVerifyOutcome =
        withContext(ioDispatcher) {
            mutex.withLock {
                val record =
                    when (val loaded = readRecord()) {
                        is ReadResult.Empty -> return@withLock PasscodeVerifyOutcome.NotConfigured
                        is ReadResult.Error -> return@withLock PasscodeVerifyOutcome.StorageUnavailable
                        is ReadResult.Ok -> loaded.record
                    }
                val now = elapsedRealtime()
                val boot = bootCount()
                val eval = throttle.evaluate(record.throttle, now, boot)
                if (eval.needsReanchorPersistence && !persistThrottle(record.copy(throttle = eval.reanchoredState))) {
                    return@withLock PasscodeVerifyOutcome.StorageUnavailable
                }
                if (eval.remainingMillis > 0L) {
                    return@withLock PasscodeVerifyOutcome.LockedOut(eval.remainingMillis)
                }
                val reservedThrottle = throttle.reserveAttempt(record.throttle, now, boot)
                val reservedRecord = record.copy(throttle = reservedThrottle)
                if (!persistThrottle(reservedRecord)) {
                    return@withLock PasscodeVerifyOutcome.StorageUnavailable
                }
                val matched =
                    runCatching { crypto.verify(candidate, record.verifier) }
                        .getOrElse { return@withLock PasscodeVerifyOutcome.StorageUnavailable }
                if (!matched) {
                    return@withLock PasscodeVerifyOutcome.Incorrect(
                        failedAttempts = reservedThrottle.failedAttempts,
                        lockoutRemainingMillis = reservedThrottle.lockoutRemainingMillis,
                    )
                }
                val cleared = record.copy(throttle = AppLockPasscodeThrottleState())
                if (!persistRecord(cleared)) {
                    return@withLock PasscodeVerifyOutcome.StorageUnavailable
                }
                throttle.clearProcessFallbackAnchor()
                PasscodeVerifyOutcome.Verified
            }
        }

    /** Persists that the biometric shortcut key was invalidated by a device biometric enrollment change. */
    suspend fun markBiometricInvalidated(): Boolean =
        withContext(ioDispatcher) {
            mutex.withLock {
                val loaded = readRecord() as? ReadResult.Ok ?: return@withLock false
                if (loaded.record.biometricInvalidated) return@withLock true
                persistRecord(loaded.record.copy(biometricInvalidated = true))
            }
        }

    /** Clears the invalidated notice once the user re-enables biometrics after passcode verification. */
    suspend fun clearBiometricInvalidated(): Boolean =
        withContext(ioDispatcher) {
            mutex.withLock {
                val loaded = readRecord() as? ReadResult.Ok ?: return@withLock false
                if (!loaded.record.biometricInvalidated) return@withLock true
                persistRecord(loaded.record.copy(biometricInvalidated = false))
            }
        }

    /** Checkpoints remaining lockout on backgrounding so legitimate reboots do not reset elapsed wait time. */
    suspend fun checkpointLockoutOnBackground() {
        withContext(ioDispatcher) {
            mutex.withLock {
                val loaded = readRecord() as? ReadResult.Ok ?: return@withLock
                val updated =
                    throttle.checkpoint(loaded.record.throttle, elapsedRealtime(), bootCount()) ?: return@withLock
                persistThrottle(loaded.record.copy(throttle = updated))
            }
        }
    }

    /** Deletes persisted passcode verifier and Keystore HMAC key after verified user disable/switch. */
    suspend fun clearPasscodeData(): Boolean =
        withContext(ioDispatcher) {
            mutex.withLock {
                throttle.clearProcessFallbackAnchor()
                val cleared = runCatching { store.clearDurably() }.getOrDefault(false)
                hmacProvider.deleteKey()
                cleared
            }
        }

    /** Distinguish a missing record from a read failure or a missing device key. */
    private fun readRecord(): ReadResult {
        val raw = runCatching { store.readAll(fresh = true) }.getOrNull()
        if (raw != null && raw.isEmpty()) return ReadResult.Empty
        val record = raw?.let(::parseStoredRecord)
        return if (record != null && crypto.isValidRecord(record.verifier) && hmacProvider.hasKey()) {
            ReadResult.Ok(record)
        } else {
            ReadResult.Error
        }
    }

    /** Advance the in-process timer only for a durable reservation, checkpoint or boot-count change. */
    private fun persistThrottle(record: PasscodeStoredRecord): Boolean {
        if (!persistRecord(record)) return false
        throttle.onThrottlePersisted(record.throttle)
        return true
    }

    /** Commit the verifier and retry state together before releasing the attempt mutex. */
    private fun persistRecord(record: PasscodeStoredRecord): Boolean =
        runCatching {
            store.replaceAllDurably(record.toStorageMap())
        }.getOrDefault(false)

    private sealed interface ReadResult {
        data object Empty : ReadResult

        data object Error : ReadResult

        data class Ok(
            val record: PasscodeStoredRecord,
        ) : ReadResult
    }

    companion object {
        private const val SECURE_FILE = "whitenoise.app_lock.passcode.v1"
        private const val STORE_KEY_ALIAS = "whitenoise.app_lock.passcode_store.aes_gcm.v1"

        internal const val KEY_VERSION = "version"
        internal const val KEY_KIND = "kind"
        internal const val KEY_SALT = "salt_b64"
        internal const val KEY_ITERATIONS = "iterations"
        internal const val KEY_MAC = "mac_b64"
        internal const val KEY_FAILED_ATTEMPTS = "failed_attempts"
        internal const val KEY_LOCKOUT_REMAINING_MS = "lockout_remaining_ms"
        internal const val KEY_LOCKOUT_ANCHOR_ELAPSED_MS = "lockout_anchor_elapsed_ms"
        internal const val KEY_LOCKOUT_ANCHOR_BOOT = "lockout_anchor_boot_count"
        internal const val KEY_BIOMETRIC_INVALIDATED = "biometric_invalidated"

        /** Creates the production Keystore-backed passcode owner for [context]. */
        fun create(
            context: Context,
            ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ): AppLockPasscodeOwner {
            val appContext = context.applicationContext ?: context
            val secureStore =
                KeystoreSecureStore(
                    context = appContext,
                    fileName = SECURE_FILE,
                    keyProvider = AndroidKeystoreSecretKeyProvider(STORE_KEY_ALIAS),
                    cacheReads = false,
                    backingPreferences = null,
                    rollbackOnFailedCommit = true,
                )
            val hmac = AndroidKeystorePasscodeHmacProvider()
            return AppLockPasscodeOwner(
                store = secureStore,
                hmacProvider = hmac,
                ioDispatcher = ioDispatcher,
                bootCount = { currentPasscodeBootCount(appContext) },
            )
        }
    }
}

/** Encode a complete record while preserving an unknown boot count as absent. */
private fun PasscodeStoredRecord.toStorageMap(): Map<String, String> =
    buildMap {
        put(AppLockPasscodeOwner.KEY_VERSION, verifier.version.toString())
        put(AppLockPasscodeOwner.KEY_KIND, verifier.kind.preferenceValue)
        put(AppLockPasscodeOwner.KEY_SALT, verifier.saltBase64)
        put(AppLockPasscodeOwner.KEY_ITERATIONS, verifier.iterations.toString())
        put(AppLockPasscodeOwner.KEY_MAC, verifier.macBase64)
        put(AppLockPasscodeOwner.KEY_FAILED_ATTEMPTS, throttle.failedAttempts.toString())
        put(AppLockPasscodeOwner.KEY_LOCKOUT_REMAINING_MS, throttle.lockoutRemainingMillis.toString())
        put(AppLockPasscodeOwner.KEY_LOCKOUT_ANCHOR_ELAPSED_MS, throttle.anchorElapsedRealtimeMillis.toString())
        throttle.anchorBootCount?.let { put(AppLockPasscodeOwner.KEY_LOCKOUT_ANCHOR_BOOT, it.toString()) }
        put(AppLockPasscodeOwner.KEY_BIOMETRIC_INVALIDATED, biometricInvalidated.toString())
    }

/** Rejects malformed or incomplete verifier/throttle records rather than defaulting counters to zero. */
private fun parseStoredRecord(map: Map<String, String>): PasscodeStoredRecord? {
    val verifier = parseVerifier(map)
    val throttle = parseThrottle(map)
    val invalidated = map[AppLockPasscodeOwner.KEY_BIOMETRIC_INVALIDATED]?.toBooleanStrictOrNull()
    if (verifier == null || throttle == null || invalidated == null) return null
    return PasscodeStoredRecord(verifier, throttle, invalidated)
}

/** A missing version or credential kind cannot select a default verification algorithm. */
private fun parseVerifier(map: Map<String, String>): AppLockPasscodeVerifierRecord? {
    val version = map[AppLockPasscodeOwner.KEY_VERSION]?.toIntOrNull()
    val kind = AppLockPasscodeKind.fromPreference(map[AppLockPasscodeOwner.KEY_KIND])
    val salt = map[AppLockPasscodeOwner.KEY_SALT]?.takeIf(String::isNotBlank)
    val iterations = map[AppLockPasscodeOwner.KEY_ITERATIONS]?.toIntOrNull()
    val mac = map[AppLockPasscodeOwner.KEY_MAC]?.takeIf(String::isNotBlank)
    if (version == null || kind == null || iterations == null) return null
    return if (salt != null && mac != null) {
        AppLockPasscodeVerifierRecord(version, kind, salt, iterations, mac)
    } else {
        null
    }
}

/** The boot counter may be absent on some devices. A malformed counter must still block admission. */
private fun parseThrottle(map: Map<String, String>): AppLockPasscodeThrottleState? {
    val failed = map[AppLockPasscodeOwner.KEY_FAILED_ATTEMPTS]?.toIntOrNull()?.takeIf { it >= 0 }
    val remaining = map[AppLockPasscodeOwner.KEY_LOCKOUT_REMAINING_MS]?.toLongOrNull()?.takeIf { it >= 0L }
    val elapsed = map[AppLockPasscodeOwner.KEY_LOCKOUT_ANCHOR_ELAPSED_MS]?.toLongOrNull()?.takeIf { it >= 0L }
    val bootRaw = map[AppLockPasscodeOwner.KEY_LOCKOUT_ANCHOR_BOOT]
    val boot = bootRaw?.toIntOrNull()?.takeIf { it >= 0 }
    val validBoot = bootRaw == null || boot != null
    if (!validBoot) return null
    return if (failed != null && remaining != null && elapsed != null) {
        AppLockPasscodeThrottleState(failed, remaining, elapsed, boot)
    } else {
        null
    }
}

/** Use the process-local fallback if the platform boot counter cannot be read. */
private fun currentPasscodeBootCount(context: Context): Int? =
    runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrNull()?.takeIf { it >= 0 }
