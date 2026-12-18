package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Gates new audio work during validation and stops existing playback at lock expiry. */
internal fun AppLockController.enforceBackgroundAudioLockBoundary(nowElapsedRealtime: Long = elapsedRealtime()): Boolean {
    if (!required || !credentialAvailable) return true
    val pendingAt = pendingBackgroundBaseline?.elapsedRealtimeMillis
    val allowed = isNotificationActionsAllowedAt(nowElapsedRealtime)
    if (!allowed && !notificationBackgroundGraceAllows(pendingAt, nowElapsedRealtime, lockDelay)) {
        cancelTtsBoundary()
        stopPrivateAudio()
    }
    return allowed
}

/** Stops background playback at the monotonic deadline, even while credential validation is pending. */
internal fun AppLockController.scheduleTtsStopAtLockBoundary(nowElapsedRealtime: Long = elapsedRealtime()) {
    cancelTtsBoundary()
    if (!required || !credentialAvailable) return
    val graceStart = notificationBackgroundedAt ?: pendingBackgroundBaseline?.elapsedRealtimeMillis
    if (graceStart == null || !notificationBackgroundGraceAllows(graceStart, nowElapsedRealtime, lockDelay)) {
        stopPrivateAudio()
        return
    }
    val deadlineElapsedRealtime = graceStart + lockDelay.delayMillis
    ttsBoundaryJob =
        lockScope.launch {
            while (required && credentialAvailable) {
                if (appInForeground() && pendingBackgroundBaseline == null) break
                val remaining = deadlineElapsedRealtime - elapsedRealtime()
                if (remaining <= 0L) {
                    stopPrivateAudio()
                    return@launch
                }
                delay(remaining.coerceAtMost(TTS_LOCK_BOUNDARY_POLL_MS))
            }
        }
}

/** Retires the playback deadline when normal foreground admission or a terminal stop takes over. */
internal fun AppLockController.cancelTtsBoundary() {
    ttsBoundaryJob?.cancel()
    ttsBoundaryJob = null
}

private const val TTS_LOCK_BOUNDARY_POLL_MS = 5_000L
