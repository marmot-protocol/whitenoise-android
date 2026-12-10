package dev.ipf.whitenoise.android.notifications

import android.app.Service

internal fun shouldStopAfterOneShotForegroundStart(
    oneShotRequested: Boolean,
    backgroundConnectionEnabled: Boolean,
): Boolean = oneShotRequested && !backgroundConnectionEnabled

internal fun isOneShotForegroundStart(
    syncNativePushRegistrationRequested: Boolean,
    trigger: ForegroundStartTrigger,
): Boolean = syncNativePushRegistrationRequested || trigger == ForegroundStartTrigger.PushWake

/**
 * Native-push sync one-shots recover through their persisted pending flag when Keep Connected is known off.
 * Push wakes stay [Service.START_STICKY] while the service owns the wake so process death mid-drain still
 * triggers interrupted-wake recovery before `PushWakeRecoveryWorker` is enqueued.
 */
internal fun foregroundStartReturnMode(
    syncNativePushRegistrationRequested: Boolean,
    trigger: ForegroundStartTrigger,
    pendingUserOwnedStart: Boolean,
    backgroundConnectionEnabled: Boolean?,
): Int {
    val nativeSyncOnly = syncNativePushRegistrationRequested && trigger != ForegroundStartTrigger.PushWake
    return if (nativeSyncOnly && !pendingUserOwnedStart && backgroundConnectionEnabled == false) {
        Service.START_NOT_STICKY
    } else {
        Service.START_STICKY
    }
}
