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
    private var observedState: AppLockPasscodeThrottleState? = null
    private var observedAnchor = 0L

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
        val remaining = state.lockoutRemainingMillis.coerceAtMost(MAX_LOCKOUT_MILLIS)
        val sameBoot =
            currentBootCount != null &&
                state.anchorBootCount == currentBootCount &&
                state.anchorElapsedRealtimeMillis in 0L..nowElapsedRealtime
        val now = nowElapsedRealtime.coerceAtLeast(0L)
        val anchor =
            when {
                sameBoot -> state.anchorElapsedRealtimeMillis
                state == observedState &&
                    observedAnchor <= now &&
                    (currentBootCount == null || state.anchorBootCount == null) -> observedAnchor
                else -> now
            }
        val left = (remaining - (now - anchor)).coerceAtLeast(0L)
        return if (currentBootCount != null && !sameBoot) {
            // Keep the previous observation until the new boot metadata is durable.
            val updated =
                state.copy(
                    lockoutRemainingMillis = left,
                    anchorElapsedRealtimeMillis = now,
                    anchorBootCount = currentBootCount,
                )
            PasscodeThrottleEvaluation(left, needsReanchorPersistence = true, reanchoredState = updated)
        } else {
            observedState = state
            observedAnchor = anchor
            PasscodeThrottleEvaluation(left, needsReanchorPersistence = false, reanchoredState = state)
        }
    }

    /** Computes the state to reserve durably for an incoming verification attempt before KDF execution. */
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
        )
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
            )
    }

    /** Count from the write even when the next read is delayed until the user retries. */
    fun onThrottlePersisted(state: AppLockPasscodeThrottleState) {
        observedState = state
        observedAnchor = state.anchorElapsedRealtimeMillis
    }

    /** Clears process-local fallback state when lockout resets. */
    fun clearProcessFallbackAnchor() {
        observedState = null
        observedAnchor = 0L
    }

    companion object {
        const val LOCKOUT_THRESHOLD_ATTEMPTS = 5
        const val MAX_LOCKOUT_MILLIS = 60L * 60_000L
    }
}
