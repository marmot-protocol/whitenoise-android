package dev.ipf.whitenoise.android

import dev.ipf.whitenoise.android.state.AppPhase

internal const val MAX_RETAINED_SYSTEM_SPLASH_MILLIS = 300L

/**
 * The platform splash is deliberately brief for ordinary startup. An unresolved inbound share instead remains protected
 * until its picker request and local recipient projection can own the first app-rendered frame. App lock, onboarding,
 * and failure phases still release to their explicit gate surface.
 */
internal fun shouldRetainSystemSplash(
    phase: AppPhase,
    elapsedMs: Long,
    firstUsefulFrameReady: Boolean = true,
    pendingShareFirstFrameReady: Boolean? = null,
): Boolean =
    when {
        pendingShareFirstFrameReady != null && phase == AppPhase.Bootstrapping -> true
        pendingShareFirstFrameReady != null && phase == AppPhase.Ready -> !pendingShareFirstFrameReady
        else ->
            elapsedMs < MAX_RETAINED_SYSTEM_SPLASH_MILLIS &&
                (phase == AppPhase.Bootstrapping || (phase == AppPhase.Ready && !firstUsefulFrameReady))
    }
