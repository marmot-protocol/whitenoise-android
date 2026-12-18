package dev.ipf.whitenoise.android.state

/**
 * Persisted attempt-throttle state for White Noise passcode verification.
 *
 * Lockouts are timed strictly by monotonic [android.os.SystemClock.elapsedRealtime] paired with
 * [android.provider.Settings.Global.BOOT_COUNT]. Wall-clock changes never shorten a wait.
 */
internal data class AppLockPasscodeThrottleState(
    val failedAttempts: Int = 0,
    val lockoutRemainingMillis: Long = 0L,
    val anchorElapsedRealtimeMillis: Long = 0L,
    val anchorBootCount: Int? = null,
)

/** Result of evaluating [AppLockPasscodeThrottleState] at the current monotonic reading and boot count. */
internal data class PasscodeThrottleEvaluation(
    val remainingMillis: Long,
    val needsReanchorPersistence: Boolean,
    val reanchoredState: AppLockPasscodeThrottleState,
)

/**
 * Exponential lockout schedule after 5 failed passcode attempts, capped at 60 minutes per attempt.
 * No automatic wipe is ever triggered.
 */
internal fun passcodeLockoutDurationMillis(failedAttempts: Int): Long =
    when {
        failedAttempts < AppLockPasscodeThrottle.LOCKOUT_THRESHOLD_ATTEMPTS -> 0L
        failedAttempts == 5 -> 30_000L
        failedAttempts == 6 -> 60_000L
        failedAttempts == 7 -> 5L * 60_000L
        failedAttempts == 8 -> 15L * 60_000L
        failedAttempts == 9 -> 30L * 60_000L
        else -> 60L * 60_000L
    }

/**
 * Computes remaining passcode lockout duration across same-boot elapsed time, reboots, and missing boot counts.
 *
 * When [currentBootCount] is unavailable (`null`), a process-local monotonic anchor is established once per
 * process so the wait always counts down to zero in bounded time while resetting conservatively on app restart.
 */
internal class AppLockPasscodeThrottle {
    private var missingBootAnchorKey: Pair<Int, Long>? = null
    private var missingBootAnchorElapsed: Long? = null

    /** Evaluates remaining wait time at ([nowElapsedRealtime], [currentBootCount]). */
    fun evaluate(
        state: AppLockPasscodeThrottleState,
        nowElapsedRealtime: Long,
        currentBootCount: Int?,
    ): PasscodeThrottleEvaluation {
        if (state.lockoutRemainingMillis <= 0L) {
            clearProcessFallbackAnchor()
            return PasscodeThrottleEvaluation(
                remainingMillis = 0L,
                needsReanchorPersistence = false,
                reanchoredState = state.copy(lockoutRemainingMillis = 0L),
            )
        }
        val storedRemaining = state.lockoutRemainingMillis.coerceAtMost(MAX_LOCKOUT_MILLIS)
        if (currentBootCount != null) {
            clearProcessFallbackAnchor()
            val sameBoot =
                state.anchorBootCount == currentBootCount &&
                    state.anchorElapsedRealtimeMillis >= 0L &&
                    nowElapsedRealtime >= state.anchorElapsedRealtimeMillis
            if (sameBoot) {
                val elapsed = (nowElapsedRealtime - state.anchorElapsedRealtimeMillis).coerceAtLeast(0L)
                val remaining = (storedRemaining - elapsed).coerceAtLeast(0L)
                return PasscodeThrottleEvaluation(
                    remainingMillis = remaining,
                    needsReanchorPersistence = false,
                    reanchoredState = state,
                )
            }
            val reanchored =
                state.copy(
                    lockoutRemainingMillis = storedRemaining,
                    anchorElapsedRealtimeMillis = nowElapsedRealtime.coerceAtLeast(0L),
                    anchorBootCount = currentBootCount,
                )
            return PasscodeThrottleEvaluation(
                remainingMillis = storedRemaining,
                needsReanchorPersistence = true,
                reanchoredState = reanchored,
            )
        }
        val key = state.failedAttempts to storedRemaining
        val anchor =
            if (missingBootAnchorKey == key && missingBootAnchorElapsed != null && nowElapsedRealtime >= missingBootAnchorElapsed!!) {
                missingBootAnchorElapsed!!
            } else {
                missingBootAnchorKey = key
                missingBootAnchorElapsed = nowElapsedRealtime.coerceAtLeast(0L)
                missingBootAnchorElapsed!!
            }
        val elapsed = (nowElapsedRealtime - anchor).coerceAtLeast(0L)
        val remaining = (storedRemaining - elapsed).coerceAtLeast(0L)
        return PasscodeThrottleEvaluation(
            remainingMillis = remaining,
            needsReanchorPersistence = false,
            reanchoredState = state,
        )
    }

    /** Produces the durably-reserved state for an incoming verification attempt before KDF execution. */
    fun reserveAttempt(
        current: AppLockPasscodeThrottleState,
        nowElapsedRealtime: Long,
        currentBootCount: Int?,
    ): AppLockPasscodeThrottleState {
        clearProcessFallbackAnchor()
        val nextFailures =
            if (current.failedAttempts >= Int.MAX_VALUE) Int.MAX_VALUE else current.failedAttempts + 1
        val nextWait = passcodeLockoutDurationMillis(nextFailures)
        return AppLockPasscodeThrottleState(
            failedAttempts = nextFailures,
            lockoutRemainingMillis = nextWait,
            anchorElapsedRealtimeMillis = nowElapsedRealtime.coerceAtLeast(0L),
            anchorBootCount = currentBootCount,
        )
    }

    /** Produces a checkpointed state on backgrounding so a legitimate reboot keeps actual remaining time. */
    fun checkpoint(
        current: AppLockPasscodeThrottleState,
        nowElapsedRealtime: Long,
        currentBootCount: Int?,
    ): AppLockPasscodeThrottleState? {
        if (current.lockoutRemainingMillis <= 0L) return null
        val eval = evaluate(current, nowElapsedRealtime, currentBootCount)
        if (eval.remainingMillis >= current.lockoutRemainingMillis && !eval.needsReanchorPersistence) return null
        clearProcessFallbackAnchor()
        return current.copy(
            lockoutRemainingMillis = eval.remainingMillis,
            anchorElapsedRealtimeMillis = nowElapsedRealtime.coerceAtLeast(0L),
            anchorBootCount = currentBootCount,
        )
    }

    /** Clears process-local fallback state when lockout resets or re-anchors. */
    fun clearProcessFallbackAnchor() {
        missingBootAnchorKey = null
        missingBootAnchorElapsed = null
    }

    companion object {
        const val LOCKOUT_THRESHOLD_ATTEMPTS = 5
        const val MAX_LOCKOUT_MILLIS = 60L * 60_000L
    }
}
