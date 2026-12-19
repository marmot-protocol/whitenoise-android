package dev.ipf.whitenoise.android.state

import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.biometric.BiometricManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.R

internal val APP_LOCK_ALLOWED_AUTHENTICATORS: Int =
    BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL

/** Strong biometrics only — never accepts OS device PIN, pattern, or password. */
internal const val APP_LOCK_PASSCODE_BIOMETRIC_AUTHENTICATORS: Int =
    BiometricManager.Authenticators.BIOMETRIC_STRONG

/** Configured App Lock unlock method. Unknown persisted values fail closed as [Corrupt]. */
enum class AppLockMethod(
    val preferenceValue: String,
) {
    DeviceCredential("device"),
    Passcode("passcode"),
    Corrupt("corrupt"),
    ;

    companion object {
        /**
         * Resolves a stored method value. A missing preference maps to [DeviceCredential] for existing installs;
         * an unrecognized non-null value while App Lock is required fails closed as [Corrupt] and never downgrades
         * to [DeviceCredential].
         */
        fun fromPreference(
            value: String?,
            required: Boolean,
        ): AppLockMethod =
            when (value) {
                null, DeviceCredential.preferenceValue -> DeviceCredential
                Passcode.preferenceValue -> Passcode
                else -> if (required) Corrupt else DeviceCredential
            }
    }
}

/**
 * Legacy device-lock writes update only the Boolean and may finish after a switch to passcode.
 * Only an explicit switch back to device credentials may clear the passcode requirement.
 */
internal fun SharedPreferences.appLockRequired(): Boolean =
    runCatching {
        getBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, false) ||
            AppLockMethod.fromPreference(getString(AppLockPasscodeController.APP_LOCK_METHOD_KEY, null), required = true) !=
            AppLockMethod.DeviceCredential
    }.getOrDefault(true)

/** Reports whether the device currently has strong biometrics enrolled for the optional passcode shortcut. */
internal fun isStrongBiometricAvailable(context: Context): Boolean {
    val appContext = context.applicationContext ?: context
    return runCatching {
        BiometricManager.from(appContext).canAuthenticate(APP_LOCK_PASSCODE_BIOMETRIC_AUTHENTICATORS) ==
            BiometricManager.BIOMETRIC_SUCCESS
    }.getOrDefault(false)
}

enum class AppLockDelay(
    val preferenceValue: String,
    val delayMillis: Long,
    @param:StringRes val labelRes: Int,
) {
    Immediately("immediately", 0L, R.string.app_lock_delay_immediately),
    OneMinute("1m", 60_000L, R.string.app_lock_delay_one_minute),
    FiveMinutes("5m", 5L * 60_000L, R.string.app_lock_delay_five_minutes),
    FifteenMinutes("15m", 15L * 60_000L, R.string.app_lock_delay_fifteen_minutes),
    ;

    companion object {
        fun fromPreference(value: String?): AppLockDelay = entries.firstOrNull { it.preferenceValue == value } ?: Immediately
    }
}

/** Result of probing device biometric and screen-lock enrollment for App Lock decisions. */
internal enum class AppLockCredentialAvailability {
    Available,
    ConfirmedUnavailable,
    Indeterminate,
}

private val CONFIRMED_NO_CREDENTIAL_STATUSES =
    setOf(
        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED,
        BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
    )

/**
 * Classifies [BiometricManager.canAuthenticate] and [KeyguardManager.isDeviceSecure] results.
 *
 * Only an explicit non-secure keyguard combined with [BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED]
 * or [BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE] proves no credential is enrolled; transient
 * errors, [BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED], unknown codes, and unreadable services
 * fail closed as [AppLockCredentialAvailability.Indeterminate].
 */
internal fun classifyAppLockCredentialAvailability(
    biometricStatus: Int?,
    isDeviceSecure: Boolean?,
): AppLockCredentialAvailability =
    when {
        biometricStatus == BiometricManager.BIOMETRIC_SUCCESS || isDeviceSecure == true ->
            AppLockCredentialAvailability.Available
        isDeviceSecure == false && biometricStatus in CONFIRMED_NO_CREDENTIAL_STATUSES ->
            AppLockCredentialAvailability.ConfirmedUnavailable
        else -> AppLockCredentialAvailability.Indeterminate
    }

/**
 * Queries Android's biometric and keyguard services to classify credential availability.
 *
 * Short-circuits on [BiometricManager.BIOMETRIC_SUCCESS] to avoid an extra [KeyguardManager]
 * Binder IPC call when biometrics or device credentials are already confirmed usable.
 */
internal fun probeAppLockCredentialAvailability(context: Context): AppLockCredentialAvailability {
    val appContext = context.applicationContext ?: context
    val biometricStatus =
        runCatching {
            BiometricManager.from(appContext).canAuthenticate(APP_LOCK_ALLOWED_AUTHENTICATORS)
        }.getOrNull()
    if (biometricStatus == BiometricManager.BIOMETRIC_SUCCESS) {
        return AppLockCredentialAvailability.Available
    }
    val isDeviceSecure =
        runCatching {
            appContext.getSystemService(KeyguardManager::class.java)?.isDeviceSecure
        }.getOrNull()
    return classifyAppLockCredentialAvailability(biometricStatus, isDeviceSecure)
}

/**
 * Returns true when a strong biometric or device screen lock is enrolled, or when the device
 * status is transient or unreadable (failing closed). Returns false only when confirmed unenrolled.
 */
internal fun isAppLockCredentialAvailable(context: Context): Boolean =
    probeAppLockCredentialAvailability(context) != AppLockCredentialAvailability.ConfirmedUnavailable

/**
 * The unlock grace baseline captured at one unlock or background event.
 *
 * [elapsedRealtimeMillis] is `SystemClock.elapsedRealtime()` at the same event. When the monotonic
 * reading or current boot cannot be verified, [Expired] is used so the lock fails closed.
 */
internal data class AppLockBaseline(
    val wallMillis: Long,
    val elapsedRealtimeMillis: Long?,
) {
    companion object {
        val Expired = AppLockBaseline(wallMillis = 0L, elapsedRealtimeMillis = null)
    }
}

/**
 * The grace period expires when either clock says it has: a wall clock set backwards past the
 * baseline counts as expired, and when a monotonic reading is supplied, a missing or expired
 * boot-relative baseline fails closed.
 */
internal fun shouldShowAppLock(
    requireUnlock: Boolean,
    credentialAvailable: Boolean,
    lastUnlockedAtMillis: Long,
    nowMillis: Long,
    delay: AppLockDelay,
    lastUnlockedAtElapsedRealtime: Long? = null,
    nowElapsedRealtime: Long? = null,
): Boolean {
    if (!requireUnlock || !credentialAvailable) return false
    val monotonicExpired =
        nowElapsedRealtime != null &&
            (
                lastUnlockedAtElapsedRealtime == null ||
                    clockGraceExpired(lastUnlockedAtElapsedRealtime, nowElapsedRealtime, delay)
            )
    return monotonicExpired || clockGraceExpired(lastUnlockedAtMillis, nowMillis, delay)
}

private fun clockGraceExpired(
    baseline: Long,
    now: Long,
    delay: AppLockDelay,
): Boolean = now < baseline || now - baseline >= delay.delayMillis

internal fun shouldRefreshAppLockDelayBaselineOnBackground(
    requireUnlock: Boolean,
    credentialAvailable: Boolean,
    lockScreenVisible: Boolean,
): Boolean = requireUnlock && credentialAvailable && !lockScreenVisible

/** Checks the monotonic grace period. A background-only process has no authenticated baseline. */
internal fun notificationBackgroundGraceAllows(
    backgroundedAt: Long?,
    now: Long,
    delay: AppLockDelay,
): Boolean = backgroundedAt != null && now - backgroundedAt in 0L until delay.delayMillis

/** A visible lock always wins; enabling App Lock requires an authenticated foreground session or grace. */
internal fun notificationActionsAllowed(
    appLockScreenVisible: Boolean,
    requireUnlock: Boolean,
    credentialAvailable: Boolean,
    authenticatedSessionAvailable: Boolean,
): Boolean = !appLockScreenVisible && (!requireUnlock || credentialAvailable && authenticatedSessionAvailable)

internal fun shouldSecureAppLockWindowWhileBackgrounded(requireUnlock: Boolean): Boolean = requireUnlock

internal fun shouldReattachAppUnlockPrompt(
    hasActiveSession: Boolean,
    hasAttachedHost: Boolean,
    retainedHostSessionMatches: Boolean,
): Boolean = hasActiveSession && hasAttachedHost && retainedHostSessionMatches

/**
 * Process-local ownership for one AndroidX biometric/device-credential prompt.
 *
 * The prompt itself survives Activity recreation inside AndroidX. Keeping its
 * logical session here lets the replacement Activity atomically own the new
 * callback without launching a second prompt. The host token rejects callbacks
 * from the replaced Activity, while the session token makes terminal callbacks
 * idempotent.
 */
internal data class AppUnlockSessionState(
    val latestSessionId: Long = 0L,
    val activeSessionId: Long? = null,
    val activeHostId: Long? = null,
    val foregroundReturnExpiresAtElapsedRealtime: Long? = null,
) {
    fun begin(): AppUnlockSessionState {
        if (activeSessionId != null) return this
        val nextSessionId = if (latestSessionId == Long.MAX_VALUE) 1L else latestSessionId + 1L
        return copy(
            latestSessionId = nextSessionId,
            activeSessionId = nextSessionId,
            activeHostId = null,
            foregroundReturnExpiresAtElapsedRealtime = null,
        )
    }

    fun attachHost(
        sessionId: Long,
        hostId: Long,
        replaceExistingHost: Boolean,
    ): AppUnlockSessionState? {
        val occupiedByAnotherHost = activeHostId != null && activeHostId != hostId && !replaceExistingHost
        if (activeSessionId != sessionId || occupiedByAnotherHost) return null
        return copy(activeHostId = hostId)
    }

    fun owns(
        sessionId: Long,
        hostId: Long,
    ): Boolean = activeSessionId == sessionId && activeHostId == hostId

    fun complete(
        sessionId: Long,
        hostId: Long,
        foregroundReturnExpiresAtElapsedRealtime: Long?,
    ): AppUnlockSessionState? =
        if (!owns(sessionId, hostId)) {
            null
        } else {
            copy(
                activeSessionId = null,
                activeHostId = null,
                foregroundReturnExpiresAtElapsedRealtime = foregroundReturnExpiresAtElapsedRealtime,
            )
        }

    /** Completes the unlock session without a foreground-return window. */
    fun terminate(
        sessionId: Long,
        hostId: Long,
    ): AppUnlockSessionState? = complete(sessionId, hostId, foregroundReturnExpiresAtElapsedRealtime = null)

    /** Whether the foreground-return window is still open at [nowElapsedRealtime]. */
    fun foregroundReturnIsValid(nowElapsedRealtime: Long): Boolean =
        foregroundReturnExpiresAtElapsedRealtime?.let {
            nowElapsedRealtime <= it
        } == true

    fun clearForegroundReturn(): AppUnlockSessionState = copy(foregroundReturnExpiresAtElapsedRealtime = null)

    fun clear(): AppUnlockSessionState =
        copy(
            activeSessionId = null,
            activeHostId = null,
            foregroundReturnExpiresAtElapsedRealtime = null,
        )
}

/** Observable process owner around the immutable app-unlock session state. */
internal class AppUnlockSessionController {
    private var state by mutableStateOf(AppUnlockSessionState())

    val latestSessionId: Long get() = state.latestSessionId
    val activeSessionId: Long? get() = state.activeSessionId
    val hasAttachedHost: Boolean get() = state.activeHostId != null

    fun begin(): Boolean = updateIfChanged(state.begin())

    fun clear() {
        state = state.clear()
    }

    fun attachHost(
        sessionId: Long,
        hostId: Long,
        replaceExistingHost: Boolean,
    ): Boolean = state.attachHost(sessionId, hostId, replaceExistingHost)?.let(::update) ?: false

    fun owns(
        sessionId: Long,
        hostId: Long,
    ): Boolean = state.owns(sessionId, hostId)

    fun complete(
        sessionId: Long,
        hostId: Long,
        foregroundReturnExpiresAtElapsedRealtime: Long?,
    ): Boolean = state.complete(sessionId, hostId, foregroundReturnExpiresAtElapsedRealtime)?.let(::update) ?: false

    fun terminate(
        sessionId: Long,
        hostId: Long,
    ): Boolean = state.terminate(sessionId, hostId)?.let(::update) ?: false

    fun consumeForegroundReturn(nowElapsedRealtime: Long): Boolean {
        if (state.foregroundReturnExpiresAtElapsedRealtime == null) return false
        val valid = state.foregroundReturnIsValid(nowElapsedRealtime)
        state = state.clearForegroundReturn()
        return valid
    }

    fun clearForegroundReturn() {
        state = state.clearForegroundReturn()
    }

    private fun updateIfChanged(next: AppUnlockSessionState): Boolean {
        if (next == state) return false
        state = next
        return true
    }

    private fun update(next: AppUnlockSessionState): Boolean {
        state = next
        return true
    }
}
