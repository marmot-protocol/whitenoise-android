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

/** Delays for the fifth and subsequent failures, capped at one hour without erasing any data. */
private val retryDelaysMillis = longArrayOf(30_000L, 60_000L, 300_000L, 900_000L, 1_800_000L)

/** Map a reserved attempt to a wait without indexing beyond the one-hour cap. */
internal fun passcodeLockoutDurationMillis(failedAttempts: Int): Long {
    if (failedAttempts < AppLockPasscodeThrottle.LOCKOUT_THRESHOLD_ATTEMPTS) return 0L
    val index = failedAttempts - AppLockPasscodeThrottle.LOCKOUT_THRESHOLD_ATTEMPTS
    return retryDelaysMillis.getOrElse(index) { AppLockPasscodeThrottle.MAX_LOCKOUT_MILLIS }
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
        return if (currentBootCount != null) {
            evaluateKnownBoot(state, nowElapsedRealtime, currentBootCount, storedRemaining)
        } else {
            evaluateUnknownBoot(state, nowElapsedRealtime, storedRemaining)
        }
    }

    /** Only credit time that demonstrably elapsed on the same boot. */
    private fun evaluateKnownBoot(
        state: AppLockPasscodeThrottleState,
        nowElapsedRealtime: Long,
        currentBootCount: Int,
        storedRemaining: Long,
    ): PasscodeThrottleEvaluation {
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

    /** Keep one process-local countdown when Android cannot supply a boot number. */
    private fun evaluateUnknownBoot(
        state: AppLockPasscodeThrottleState,
        nowElapsedRealtime: Long,
        storedRemaining: Long,
    ): PasscodeThrottleEvaluation {
        val key = state.failedAttempts to storedRemaining
        val previous = missingBootAnchorElapsed
        val anchor =
            if (missingBootAnchorKey == key && previous != null && nowElapsedRealtime >= previous) {
                previous
            } else {
                missingBootAnchorKey = key
                nowElapsedRealtime.coerceAtLeast(0L).also { missingBootAnchorElapsed = it }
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
        val nextFailures =
            if (current.failedAttempts >= Int.MAX_VALUE) Int.MAX_VALUE else current.failedAttempts + 1
        val nextWait = passcodeLockoutDurationMillis(nextFailures)
        return AppLockPasscodeThrottleState(
            failedAttempts = nextFailures,
            lockoutRemainingMillis = nextWait,
            anchorElapsedRealtimeMillis = nowElapsedRealtime.coerceAtLeast(0L),
            anchorBootCount = currentBootCount,
        ).also(::seedProcessFallbackAnchor)
    }

    /** Produces a checkpointed state on backgrounding so a legitimate reboot keeps actual remaining time. */
    fun checkpoint(
        current: AppLockPasscodeThrottleState,
        nowElapsedRealtime: Long,
        currentBootCount: Int?,
    ): AppLockPasscodeThrottleState? {
        val eval = evaluate(current, nowElapsedRealtime, currentBootCount)
        if (eval.remainingMillis >= current.lockoutRemainingMillis && !eval.needsReanchorPersistence) return null
        return current
            .copy(
                lockoutRemainingMillis = eval.remainingMillis,
                anchorElapsedRealtimeMillis = nowElapsedRealtime.coerceAtLeast(0L),
                anchorBootCount = currentBootCount,
            ).also(::seedProcessFallbackAnchor)
    }

    /** Count from the write even when the next read is delayed until the user retries. */
    private fun seedProcessFallbackAnchor(state: AppLockPasscodeThrottleState) {
        clearProcessFallbackAnchor()
        if (state.anchorBootCount == null && state.lockoutRemainingMillis > 0) {
            missingBootAnchorKey = state.failedAttempts to state.lockoutRemainingMillis
            missingBootAnchorElapsed = state.anchorElapsedRealtimeMillis
        }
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
