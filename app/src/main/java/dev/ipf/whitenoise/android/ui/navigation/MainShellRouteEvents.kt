package dev.ipf.whitenoise.android.ui.navigation

/** Releases the process-owned priority window, only for [requestId] when one is given. */
internal fun MainShellStateHolder.releaseNotificationFirstFrameGate(requestId: Long? = null) {
    notificationFirstFrame.release(requestId)
}
