package dev.ipf.whitenoise.android.state

import android.os.SystemClock

/**
 * Gates best-effort [WhiteNoiseAppState.catchUpAfterForegroundActivation] so a
 * foreground resume does not fan out overlapping catch-up work.
 */
internal object ForegroundCatchUpPolicy {
    const val BRIEF_SWITCH_COOLDOWN_MILLIS = 15_000L

    fun shouldCatchUp(
        appPhase: AppPhase,
        isCatchUpRunning: Boolean,
        appInForeground: Boolean,
    ): Boolean =
        appPhase == AppPhase.Ready &&
            !isCatchUpRunning &&
            appInForeground
}

/**
 * Suppresses redundant foreground catch-ups after brief app switches when the same account,
 * runtime, and network generation already completed a catch-up within [cooldownMillis] and no
 * push wake arrived in the meantime.
 */
internal class ForegroundCatchUpCooldown(
    private val cooldownMillis: Long = ForegroundCatchUpPolicy.BRIEF_SWITCH_COOLDOWN_MILLIS,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val lock = Any()
    private var lastSucceededKey: AccountCatchUpKey? = null
    private var lastSucceededAtMs: Long = Long.MIN_VALUE

    /**
     * Returns true when [currentKey] already completed a catch-up within [cooldownMillis] and
     * [pendingPushWakeGeneration] is definitively zero (never skipping when storage read failed or a push woke us).
     */
    fun shouldSkip(
        currentKey: AccountCatchUpKey,
        pendingPushWakeGeneration: Long?,
    ): Boolean {
        if (pendingPushWakeGeneration != 0L) return false
        val now = elapsedRealtimeMs()
        return synchronized(lock) {
            lastSucceededKey == currentKey &&
                lastSucceededAtMs != Long.MIN_VALUE &&
                now - lastSucceededAtMs in 0L until cooldownMillis
        }
    }

    /** Records a completed catch-up for [key] at the current monotonic clock time. */
    fun recordSuccess(key: AccountCatchUpKey) {
        val now = elapsedRealtimeMs()
        synchronized(lock) {
            lastSucceededKey = key
            lastSucceededAtMs = now
        }
    }
}
